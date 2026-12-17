// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../precomp.hpp"
#include "super_scale.hpp"
#include "inference_profile.h"
#include "datareader.h"
#ifdef SR_USE_OPT_MODEL
#include "sr_opt.id.h"
#include "sr_opt.mem.h"
#else
#include "sr.id.h"
#include "sr.mem.h"
#endif

namespace cv {
namespace wechat_qrcode {
int SuperScale::init() {
    return init(sr_param_bin, sizeof(sr_param_bin), sr_bin, sizeof(sr_bin));
}

int SuperScale::init(const unsigned char* param_mem, size_t param_size,
                     const unsigned char* model_mem, size_t model_size) {
    net_loaded_ = false;
    srnet_.opt.num_threads = 1;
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
    if (src.empty() || src.cols <= 0 || src.rows <= 0) {
        return Mat();
    }
    Mat dst = src;
    if (scale == 1.0) {  // src
        ZZT_PROFILE_SET_SCALE_MODE(ZZT_PROFILE_SCALE_MODE_IDENTITY);
        return dst;
    }

    int width = src.cols;
    int height = src.rows;
    int target_width = static_cast<int>(width * scale);
    int target_height = static_cast<int>(height * scale);
    if (target_width <= 0 || target_height <= 0) {
        return Mat();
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
            dst.create(target_height, target_width, CV_8UC1);
            if (dst.empty()) {
                return Mat();
            }
            ncnn::Mat ncnn_src = ncnn::Mat::from_pixels(src.data, ncnn::Mat::PIXEL_GRAY, src.cols, src.rows);
            if (ncnn_src.empty()) {
                return Mat();
            }
            ncnn::Mat ncnn_dst;
            ncnn::resize_bicubic(ncnn_src, ncnn_dst, target_width, target_height, srnet_.opt);
            if (ncnn_dst.empty()) {
                return Mat();
            }
            ncnn_dst.to_pixels(dst.data, ncnn::Mat::PIXEL_GRAY);
        }
    } else if (scale < 1.0) {  // downsample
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