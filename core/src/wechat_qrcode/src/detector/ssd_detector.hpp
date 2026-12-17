// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.

#ifndef __DETECTOR_SSD_DETECTOR_HPP_
#define __DETECTOR_SSD_DETECTOR_HPP_

#include <stdio.h>

#include <vector>

#include "net.h"
#include "simpleocv.h"

namespace cv {
namespace wechat_qrcode {
class SSDDetector;
}  // namespace wechat_qrcode
}  // namespace cv

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
namespace zzt::qrcode::eval_hooks {
struct SsdDetection;
std::vector<SsdDetection> ssd_forward_from_f32(cv::wechat_qrcode::SSDDetector& detector,
                                               const ncnn::Mat& ncnn_input, int orig_w, int orig_h);
}  // namespace zzt::qrcode::eval_hooks
#endif

namespace cv {
namespace wechat_qrcode {

class SSDDetector {
public:
    SSDDetector(){};
    ~SSDDetector(){};
    int init();
    int init(const unsigned char* param_mem, size_t param_size, const unsigned char* model_mem, size_t model_size);
    std::vector<Mat> forward(Mat img, const int target_width, const int target_height);

private:
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
    friend std::vector<zzt::qrcode::eval_hooks::SsdDetection> zzt::qrcode::eval_hooks::ssd_forward_from_f32(
        cv::wechat_qrcode::SSDDetector&, const ncnn::Mat&, int, int);
#endif
    ncnn::Net net_;

};

}  // namespace wechat_qrcode
}  // namespace cv
#endif  // __DETECTOR_SSD_DETECTOR_HPP_
