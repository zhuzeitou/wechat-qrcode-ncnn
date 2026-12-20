// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../precomp.hpp"
#include "super_scale.hpp"
#include "inference_profile.h"
#include "ncnn_pool_allocator.h"
#include "datareader.h"
#include <climits>
#include <memory>
#include <new>
#ifdef SR_USE_OPT_MODEL
#include "sr_opt.id.h"
#include "sr_opt.mem.h"
#else
#include "sr.id.h"
#include "sr.mem.h"
#endif

namespace cv {
namespace wechat_qrcode {
namespace {
#if defined(_MSC_VER) || defined(__GNUC__) || defined(__clang__)
#define ZZT_RESTRICT __restrict
#else
#define ZZT_RESTRICT
#endif

// Half-pixel centers at 2x land at s + 1/4 and s + 3/4. For A = -0.75
// both kernels are exact multiples of 1/256. Keep ncnn's float tap order:
// an overshooting partial sum can round before the final U8 truncation.
template <int A, int B, int C = 0, int D = 0>
inline float cubic(float a, float b, float c = 0, float d = 0) {
    float sum = a * (A / 256.f) + b * (B / 256.f);
    if constexpr (C != 0) sum += c * (C / 256.f);
    if constexpr (D != 0) sum += d * (D / 256.f);
    return sum;
}

inline float quarter(float a, float b, float c, float d) {
    return cubic<-27, 225, 67, -9>(a, b, c, d);
}

inline float threeQuarters(float a, float b, float c, float d) {
    return cubic<-9, 67, 225, -27>(a, b, c, d);
}

struct Border {
    float first, second, third;
};

// Merge repeated taps before multiplying, including at the right/bottom
// edge where the source samples must still be accumulated in forward order.
inline Border leading(float a, float b, float c) {
    return {cubic<283, -27>(a, b), cubic<198, 67, -9>(a, b, c), cubic<58, 225, -27>(a, b, c)};
}

inline Border trailing(float a, float b, float c) {
    return {cubic<-27, 225, 58>(a, b, c), cubic<-9, 67, 198>(a, b, c), cubic<-27, 283>(b, c)};
}

inline unsigned char toGray(float value) {
    return static_cast<unsigned char>(std::clamp(static_cast<int>(value), 0, 255));
}

// At 2^22, ncnn's binary32 coordinates round both quarter phases to
// integer source locations. Keep the phase-only loop below this limit.
constexpr int maxQuarterAxis = 1 << 22;

template <typename Sample>
float clampedCubic(int dst, int size, Sample sample) {
    if (dst > 2 * maxQuarterAxis) {
        const float pos = static_cast<float>(dst * 0.5 - 0.25);
        return sample(std::min(static_cast<int>(pos), size - 1));
    }
    const int start = (dst + 1) / 2 - 2;
    const auto tap = [&](int i) { return sample(std::clamp(start + i, 0, size - 1)); };
    return dst % 2 ? quarter(tap(0), tap(1), tap(2), tap(3))
                   : threeQuarters(tap(0), tap(1), tap(2), tap(3));
}

void hresize2xRow(const unsigned char* ZZT_RESTRICT src, float* ZZT_RESTRICT dst, int w) {
    const auto left = leading(src[0], src[1], src[2]);
    dst[0] = left.first;
    dst[1] = left.second;
    dst[2] = left.third;
    for (int x = 1; x < w - 2; ++x) {
        const float a = src[x - 1], b = src[x], c = src[x + 1], d = src[x + 2];
        dst[2 * x + 1] = quarter(a, b, c, d);
        dst[2 * x + 2] = threeQuarters(a, b, c, d);
    }
    const auto right = trailing(src[w - 3], src[w - 2], src[w - 1]);
    dst[2 * w - 3] = right.first;
    dst[2 * w - 2] = right.second;
    dst[2 * w - 1] = right.third;
}

void vresize2xPair(const float* ZZT_RESTRICT a, const float* ZZT_RESTRICT b,
                   const float* ZZT_RESTRICT c, const float* ZZT_RESTRICT d,
                   unsigned char* ZZT_RESTRICT dst, int width) {
    for (int x = 0; x < width; ++x) {
        dst[x] = toGray(quarter(a[x], b[x], c[x], d[x]));
        dst[width + x] = toGray(threeQuarters(a[x], b[x], c[x], d[x]));
    }
}

#undef ZZT_RESTRICT

void upscale2xBicubicGrayU8(const unsigned char* src, int w, int h, unsigned char* dst) {
    const int width = 2 * w;
    if (w < 4 || h < 4 || w > maxQuarterAxis || h > maxQuarterAxis) {
        // Interp::forward_small_input clamps individual taps on both axes.
        for (int y = 0; y < 2 * h; ++y) {
            for (int x = 0; x < width; ++x) {
                dst[y * width + x] = toGray(clampedCubic(y, h, [&](int sy) {
                    return clampedCubic(x, w, [&](int sx) { return src[sy * w + sx]; });
                }));
            }
        }
        return;
    }

    constexpr int stackWidth = 512;
    alignas(32) float stack[4 * stackWidth];
    std::unique_ptr<float[]> heap;
    if (width > stackWidth) {
        if (static_cast<size_t>(width) > SIZE_MAX / (4 * sizeof(float))) throw std::bad_array_new_length();
        heap.reset(new float[4 * static_cast<size_t>(width)]);
    }
    float* ring = heap ? heap.get() : stack;
    const auto row = [=](int y) { return ring + (y % 4) * width; };
    for (int y = 0; y < 3; ++y) hresize2xRow(src + y * w, row(y), w);
    for (int x = 0; x < width; ++x) {
        const auto top = leading(row(0)[x], row(1)[x], row(2)[x]);
        dst[x] = toGray(top.first);
        dst[width + x] = toGray(top.second);
        dst[2 * width + x] = toGray(top.third);
    }
    dst += 3 * width;
    for (int y = 1; y < h - 2; ++y) {
        // Only y-2 has fallen out of the four-row window.
        hresize2xRow(src + (y + 2) * w, row(y + 2), w);
        vresize2xPair(row(y - 1), row(y), row(y + 1), row(y + 2), dst, width);
        dst += 2 * width;
    }
    for (int x = 0; x < width; ++x) {
        const auto bottom = trailing(row(h - 3)[x], row(h - 2)[x], row(h - 1)[x]);
        dst[x] = toGray(bottom.first);
        dst[width + x] = toGray(bottom.second);
        dst[2 * width + x] = toGray(bottom.third);
    }
}
}  // namespace

SuperScale::SuperScale(std::shared_ptr<zzt::qrcode::NcnnMemoryPool> pool)
    : pool_(pool ? std::move(pool) : std::make_shared<zzt::qrcode::NcnnMemoryPool>()) {}

SuperScale::~SuperScale() = default;

int SuperScale::init() {
    return init(sr_param_bin, sizeof(sr_param_bin), sr_bin, sizeof(sr_bin));
}

int SuperScale::init(const unsigned char* param_mem, size_t param_size,
                     const unsigned char* model_mem, size_t model_size) {
    net_loaded_ = false;
    srnet_.opt.num_threads = 1;
    srnet_.opt.use_local_pool_allocator = false;
    if (!param_mem || !param_size || !model_mem || !model_size) {
        srnet_.clear();
        return -1;
    }
    ncnn::DataReaderFromMemory param_dr(param_mem, param_size);
    if (srnet_.load_param_bin(param_dr) != 0) {
        srnet_.clear();
        return -1;
    }
    ncnn::DataReaderFromMemory model_dr(model_mem, model_size);
    if (srnet_.load_model(model_dr) != 0) {
        srnet_.clear();
        return -1;
    }
    net_loaded_ = true;
    return 0;
}

Mat SuperScale::processImageScale(const Mat &src, float scale, const bool &use_sr,
                                  int sr_max_size) {
    const int width = src.cols;
    const int height = src.rows;
    if (width <= 0 || height <= 0) return Mat();
    // simpleocv uses signed int for rows * cols, even inside empty().
    // Bounding the output area also guarantees that each doubled axis fits.
    if (scale == 2.0 && static_cast<int64_t>(width) * height > INT_MAX / 4) return Mat();
    if (src.empty()) return Mat();
    Mat dst = src;
    if (scale == 1.0) {  // src
        ZZT_PROFILE_SET_SCALE_MODE(ZZT_PROFILE_SCALE_MODE_IDENTITY);
        return dst;
    }

    if (scale == 2.0) {  // upsample
        int SR_TH = sr_max_size;
        if (use_sr &&
            static_cast<int>(std::sqrt(static_cast<double>(width) * static_cast<double>(height))) < SR_TH &&
            net_loaded_) {
            int ret = superResoutionScale(src, dst);
            if (ret == 0 && !dst.empty()) {
                ZZT_PROFILE_SET_SCALE_MODE(ZZT_PROFILE_SCALE_MODE_SR);
                return dst;
            }
        }

        {
            ZZT_PROFILE_STAGE(scale_ns);
            ZZT_PROFILE_SET_SCALE_MODE(ZZT_PROFILE_SCALE_MODE_BICUBIC);
            dst.create(2 * height, 2 * width, CV_8UC1);
            if (dst.empty()) {
                return Mat();
            }
            upscale2xBicubicGrayU8(src.data, width, height, dst.data);
        }
    } else if (scale < 1.0) {  // downsample
        const int target_width = static_cast<int>(width * scale);
        const int target_height = static_cast<int>(height * scale);
        if (target_width <= 0 || target_height <= 0) {
            return Mat();
        }
        ZZT_PROFILE_STAGE(scale_ns);
        ZZT_PROFILE_SET_SCALE_MODE(ZZT_PROFILE_SCALE_MODE_BILINEAR);
        dst.create(target_height, target_width, CV_8UC1);
        if (dst.empty()) {
            return Mat();
        }
        ncnn::resize_bilinear_c1(src.data, width, height, dst.data, target_width, target_height);
    }

    return dst;
}

int SuperScale::superResoutionScale(const Mat &src, Mat &dst) {
    if (src.empty() || src.cols <= 0 || src.rows <= 0) {
        return -1;
    }
    ZZT_PROFILE_INC(sr_calls);
    ZZT_PROFILE_ADD(sr_input_pixels, static_cast<uint64_t>(src.cols) * src.rows);
    ncnn::Mat blob;
    {
        ZZT_PROFILE_STAGE(sr_prepare_ns);
        blob = ncnn::Mat::from_pixels(src.data, ncnn::Mat::PIXEL_GRAY, src.cols, src.rows);
        if (blob.empty()) {
            return -1;
        }
        const float norm_vals[] = { 1.f / 255.f };
        blob.substract_mean_normalize(nullptr, norm_vals);
    }

    ncnn::Mat prob;
    {
        ZZT_PROFILE_STAGE(sr_infer_ns);
        ncnn::Extractor ex = srnet_.create_extractor();
        ex.set_blob_allocator(pool_->blob_allocator());
        ex.set_workspace_allocator(pool_->workspace_allocator());
        if (ex.input(sr_param_id::BLOB_data, blob) != 0 || ex.extract(sr_param_id::BLOB_fc, prob) != 0)
            return -1;
    }
    if (prob.empty() || prob.dims < 2 || prob.h <= 0 || prob.w <= 0) {
        return -1;
    }

    ZZT_PROFILE_STAGE(sr_output_ns);
    dst = Mat(prob.h, prob.w, CV_8UC1);
    if (dst.empty()) {
        return -1;
    }

    const ncnn::Mat plane = (prob.dims >= 3) ? prob.channel(0) : prob;
    for (int row = 0; row < plane.h; row++) {
        const float* prob_row = plane.row(row);
        uint8_t* dst_row = dst.ptr<uint8_t>(row);
        for (int col = 0; col < plane.w; col++) {
            float pixel = prob_row[col] * 255.f;
            dst_row[col] = static_cast<uint8_t>(std::clamp(pixel, 0.f, 255.f));
        }
    }

    return 0;
}
}  // namespace wechat_qrcode
}  // namespace cv