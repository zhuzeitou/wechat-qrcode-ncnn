// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.

#ifndef __SCALE_SUPER_SCALE_HPP_
#define __SCALE_SUPER_SCALE_HPP_

#include <stdio.h>
#include <memory>
#include "net.h"
#include "simpleocv.h"

namespace zzt::qrcode {
class NcnnMemoryPool;
}
namespace cv {
namespace wechat_qrcode {

class SuperScale {
public:
    explicit SuperScale(std::shared_ptr<zzt::qrcode::NcnnMemoryPool> pool = nullptr);
    ~SuperScale();
    const std::shared_ptr<zzt::qrcode::NcnnMemoryPool>& memoryPool() const noexcept { return pool_; }
    int init();
    int init(const unsigned char* param_mem, size_t param_size, const unsigned char* model_mem, size_t model_size);
    Mat processImageScale(const Mat &src, float scale, const bool &use_sr, int sr_max_size = 160);

private:
    std::shared_ptr<zzt::qrcode::NcnnMemoryPool> pool_;
    ncnn::Net srnet_;
    bool net_loaded_ = false;
    int superResoutionScale(const cv::Mat &src, cv::Mat &dst);
};

}  // namespace wechat_qrcode
}  // namespace cv
#endif  // __SCALE_SUPER_SCALE_HPP_
