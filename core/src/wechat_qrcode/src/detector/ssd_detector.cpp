// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../precomp.hpp"
#include "ssd_detector.hpp"
#include "inference_profile.h"
#include "ncnn_pool_allocator.h"
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include "porting_eval_hooks.h"
#endif
#include "datareader.h"
#include <memory>
#ifdef DETECT_USE_OPT_MODEL
#include "detect_opt.id.h"
#include "detect_opt.mem.h"
#else
#include "detect.id.h"
#include "detect.mem.h"
#endif
namespace cv {
namespace wechat_qrcode {
namespace {
inline void interpolateCubic(float fx, float coeffs[4]) {
    const float A = -0.75f;
    const float fx0 = fx + 1.f;
    const float fx1 = fx;
    const float fx2 = 1.f - fx;
    coeffs[0] = A * fx0 * fx0 * fx0 - 5.f * A * fx0 * fx0 + 8.f * A * fx0 - 4.f * A;
    coeffs[1] = (A + 2.f) * fx1 * fx1 * fx1 - (A + 3.f) * fx1 * fx1 + 1.f;
    coeffs[2] = (A + 2.f) * fx2 * fx2 * fx2 - (A + 3.f) * fx2 * fx2 + 1.f;
    coeffs[3] = 1.f - coeffs[0] - coeffs[1] - coeffs[2];
}

struct CubicTaps {
    int index[4];
    float weight[4];
};

void buildAxis(CubicTaps* taps, int src, int dst) {
    const double scale = static_cast<double>(src) / dst;
    for (int i = 0; i < dst; ++i) {
        const float pos = static_cast<float>((i + 0.5) * scale - 0.5);
        const int start = static_cast<int>(std::floor(pos));
        interpolateCubic(pos - start, taps[i].weight);
        for (int k = 0; k < 4; ++k)
            taps[i].index[k] = std::clamp(start - 1 + k, 0, src - 1);
    }
}

struct SsdBicubicWorkspace {
    int src_w = 0, src_h = 0, dst_w = 0, dst_h = 0;
    std::unique_ptr<CubicTaps[]> taps;
    std::unique_ptr<float[]> rows;

    void prepare(int sw, int sh, int dw, int dh) {
        if (sw == src_w && sh == src_h && dw == dst_w && dh == dst_h) return;

        // Allocate before replacing a valid plan. Only geometry survives a frame.
        if (dw != dst_w || dh != dst_h) {
            std::unique_ptr<CubicTaps[]> next(new CubicTaps[static_cast<size_t>(dw) + dh]);
            if (dw != dst_w) rows.reset(new float[static_cast<size_t>(dw) * 4]);
            taps.swap(next);
        }
        buildAxis(taps.get(), sw, dw);
        buildAxis(taps.get() + dw, sh, dh);
        src_w = sw;
        src_h = sh;
        dst_w = dw;
        dst_h = dh;
    }
};

constexpr size_t kMaxBicubicWorkspaceBytes = 128 * 1024;
thread_local SsdBicubicWorkspace g_ssd_workspace;
thread_local bool g_ssd_workspace_in_use = false;

// Nested calls and unusual aspect ratios must not evict the normal frame's plan.
class ScopedSsdWorkspace {
    SsdBicubicWorkspace local_;
    bool cached_;

public:
    ScopedSsdWorkspace(int dw, int dh)
        : cached_(!g_ssd_workspace_in_use &&
                  (static_cast<uint64_t>(dw) + dh) * sizeof(CubicTaps) +
                          static_cast<uint64_t>(dw) * 4 * sizeof(float) <= kMaxBicubicWorkspaceBytes) {
        if (cached_) g_ssd_workspace_in_use = true;
    }
    ~ScopedSsdWorkspace() {
        if (cached_) g_ssd_workspace_in_use = false;
    }
    SsdBicubicWorkspace& get() { return cached_ ? g_ssd_workspace : local_; }
};

ncnn::Mat resizeBicubicGrayU8ToF32(const unsigned char* src,
                                   int src_w,
                                   int src_h,
                                   int dst_w,
                                   int dst_h) {
    if (!src || src_w <= 0 || src_h <= 0 || dst_w <= 0 || dst_h <= 0) {
        return ncnn::Mat();
    }

    ncnn::Mat dst(dst_w, dst_h, 1, sizeof(float));
    if (dst.empty()) {
        return ncnn::Mat();
    }

    constexpr float kInv255 = 1.f / 255.f;
    if (src_w == dst_w && src_h == dst_h) {
        float* out = dst.channel(0);
        const size_t total = static_cast<size_t>(dst_w) * static_cast<size_t>(dst_h);
        for (size_t i = 0; i < total; ++i) {
            out[i] = static_cast<float>(src[i]) * kInv255;
        }
        return dst;
    }

    ScopedSsdWorkspace scope(dst_w, dst_h);
    auto& workspace = scope.get();
    workspace.prepare(src_w, src_h, dst_w, dst_h);
    const auto* horizontal = workspace.taps.get();
    const auto* vertical = horizontal + dst_w;
    auto* row_cache = workspace.rows.get();
    // Reuse storage only: no row is valid until populated from this frame.
    int cached_sy[4] = {-1, -1, -1, -1};

    for (int dy = 0; dy < dst_h; ++dy) {
        const auto* beta = vertical[dy].weight;
        const auto* sy_taps = vertical[dy].index;
        const float* tap_ptrs[4];
        for (int t = 0; t < 4; ++t) {
            int slot = -1;
            for (int s = 0; s < 4; ++s) {
                if (cached_sy[s] == sy_taps[t]) {
                    slot = s;
                    break;
                }
            }
            if (slot < 0) {
                for (int s = 0; s < 4; ++s) {
                    bool needed = false;
                    for (int k = 0; k < 4; ++k) {
                        if (cached_sy[s] == sy_taps[k]) {
                            needed = true;
                            break;
                        }
                    }
                    if (!needed) {
                        slot = s;
                        break;
                    }
                }
                const unsigned char* src_row =
                    src + static_cast<size_t>(sy_taps[t]) * static_cast<size_t>(src_w);
                float* cache_row =
                    row_cache + static_cast<size_t>(slot) * static_cast<size_t>(dst_w);
                for (int dx = 0; dx < dst_w; ++dx) {
                    const auto* xidx = horizontal[dx].index;
                    const auto* alpha = horizontal[dx].weight;
                    cache_row[dx] = static_cast<float>(src_row[xidx[0]]) * alpha[0] +
                                    static_cast<float>(src_row[xidx[1]]) * alpha[1] +
                                    static_cast<float>(src_row[xidx[2]]) * alpha[2] +
                                    static_cast<float>(src_row[xidx[3]]) * alpha[3];
                }
                cached_sy[slot] = sy_taps[t];
            }
            tap_ptrs[t] = row_cache + static_cast<size_t>(slot) * static_cast<size_t>(dst_w);
        }

        float* dst_row = dst.row(dy);
        const float* r0 = tap_ptrs[0];
        const float* r1 = tap_ptrs[1];
        const float* r2 = tap_ptrs[2];
        const float* r3 = tap_ptrs[3];
        for (int dx = 0; dx < dst_w; ++dx) {
            const float val =
                (r0[dx] * beta[0] + r1[dx] * beta[1] + r2[dx] * beta[2] + r3[dx] * beta[3]) * kInv255;
            dst_row[dx] = std::clamp(val, 0.f, 1.f);
        }
    }

    return dst;
}

struct SsdRawDetection {
    float score;
    float x0;
    float y0;
    float x1;
    float y1;
};

inline void appendSsdDetections(const ncnn::Mat& prob, int img_w, int img_h,
                                std::vector<Mat>* point_list,
                                std::vector<SsdRawDetection>* detections) {
    if (prob.empty() || prob.dims < 2 || prob.w < 6) {
        return;
    }
    const ncnn::Mat prob_plane = (prob.dims >= 3) ? prob.channel(0) : prob;
    for (int row = 0; row < prob_plane.h; row++) {
        const float* prob_score = prob_plane.row(row);
        if (prob_score[0] == 1 && prob_score[1] > 1E-5) {
            float x0 = std::clamp(prob_score[2] * img_w, 0.f, img_w - 1.f);
            float y0 = std::clamp(prob_score[3] * img_h, 0.f, img_h - 1.f);
            float x1 = std::clamp(prob_score[4] * img_w, 0.f, img_w - 1.f);
            float y1 = std::clamp(prob_score[5] * img_h, 0.f, img_h - 1.f);
            if (x1 <= x0 || y1 <= y0) {
                continue;
            }
            if (detections) {
                detections->push_back(SsdRawDetection{prob_score[1], x0, y0, x1, y1});
            }
            if (!point_list) {
                continue;
            }
            auto point = cv::Mat(4, 2, CV_32FC1);
            point.ptr<float>(0)[0] = x0;
            point.ptr<float>(0)[1] = y0;
            point.ptr<float>(1)[0] = x1;
            point.ptr<float>(1)[1] = y0;
            point.ptr<float>(2)[0] = x1;
            point.ptr<float>(2)[1] = y1;
            point.ptr<float>(3)[0] = x0;
            point.ptr<float>(3)[1] = y1;
            point_list->push_back(point);
        }
    }
}
}  // namespace

SSDDetector::SSDDetector(std::shared_ptr<zzt::qrcode::NcnnMemoryPool> pool)
    : pool_(pool ? std::move(pool) : std::make_shared<zzt::qrcode::NcnnMemoryPool>()) {}

SSDDetector::~SSDDetector() = default;

int SSDDetector::init() {
    return init(detect_param_bin, sizeof(detect_param_bin), detect_bin, sizeof(detect_bin));
}

int SSDDetector::init(const unsigned char* param_mem, size_t param_size,
                      const unsigned char* model_mem, size_t model_size) {
    net_.opt.num_threads = 1;
    net_.opt.use_local_pool_allocator = false;
    if (!param_mem || !param_size || !model_mem || !model_size) {
        net_.clear();
        return -1;
    }
    ncnn::DataReaderFromMemory param_dr(param_mem, param_size);
    if (net_.load_param_bin(param_dr) != 0) {
        net_.clear();
        return -1;
    }
    ncnn::DataReaderFromMemory model_dr(model_mem, model_size);
    if (net_.load_model(model_dr) != 0) {
        net_.clear();
        return -1;
    }
    return 0;
}

vector<Mat> SSDDetector::forward(Mat img, const int target_width, const int target_height) {
    vector<Mat> point_list;
    int img_w = img.cols;
    int img_h = img.rows;
    if (img.empty() || img_w <= 0 || img_h <= 0 || target_width <= 0 || target_height <= 0) {
        return point_list;
    }

    ZZT_PROFILE_SET(ssd_input_width, target_width);
    ZZT_PROFILE_SET(ssd_input_height, target_height);
    ncnn::Mat ncnn_input = [&] {
        ZZT_PROFILE_STAGE(ssd_resize_ns);
        return resizeBicubicGrayU8ToF32(img.data, img_w, img_h, target_width, target_height);
    }();
    if (ncnn_input.empty()) {
        return point_list;
    }

    ncnn::Mat prob;
    {
        ZZT_PROFILE_STAGE(ssd_infer_ns);
        ncnn::Extractor ex = net_.create_extractor();
        ex.set_blob_allocator(pool_->blob_allocator());
        ex.set_workspace_allocator(pool_->workspace_allocator());
        if (ex.input(detect_param_id::BLOB_data, ncnn_input) != 0 ||
            ex.extract(detect_param_id::BLOB_detection_output, prob) != 0)
            return point_list;
    }
    if (prob.empty() || prob.dims < 2 || prob.w < 6) {
        return point_list;
    }

    ZZT_PROFILE_STAGE(ssd_postprocess_ns);
    appendSsdDetections(prob, img_w, img_h, &point_list, nullptr);
    ZZT_PROFILE_ADD(ssd_candidate_count, static_cast<uint32_t>(point_list.size()));
    return point_list;
}
}  // namespace wechat_qrcode
}  // namespace cv

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
namespace zzt::qrcode::eval_hooks {

ncnn::Mat ssd_resize_bicubic_gray_u8_to_f32(const unsigned char* src, int src_w, int src_h, int dst_w,
                                            int dst_h) {
    return cv::wechat_qrcode::resizeBicubicGrayU8ToF32(src, src_w, src_h, dst_w, dst_h);
}

std::vector<SsdDetection> ssd_forward_from_f32(cv::wechat_qrcode::SSDDetector& detector,
                                               const ncnn::Mat& ncnn_input, int orig_w, int orig_h) {
    std::vector<SsdDetection> detections;
    if (ncnn_input.empty() || orig_w <= 0 || orig_h <= 0) {
        return detections;
    }
    ncnn::Mat prob;
    ncnn::Extractor ex = detector.net_.create_extractor();
    ex.set_blob_allocator(detector.pool_->blob_allocator());
    ex.set_workspace_allocator(detector.pool_->workspace_allocator());
    if (ex.input(::detect_param_id::BLOB_data, ncnn_input) != 0 ||
        ex.extract(::detect_param_id::BLOB_detection_output, prob) != 0) {
        return detections;
    }
    std::vector<cv::wechat_qrcode::SsdRawDetection> raw;
    cv::wechat_qrcode::appendSsdDetections(prob, orig_w, orig_h, nullptr, &raw);
    detections.reserve(raw.size());
    for (const auto& d : raw) {
        detections.push_back(SsdDetection{d.score, d.x0, d.y0, d.x1, d.y1});
    }
    return detections;
}

}  // namespace zzt::qrcode::eval_hooks
#endif
