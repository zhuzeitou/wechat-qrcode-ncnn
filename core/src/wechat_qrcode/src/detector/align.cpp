// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../precomp.hpp"
#include "align.hpp"

using std::max;
using std::min;
namespace cv {
namespace wechat_qrcode {

Align::Align() : crop_x_(0), crop_y_(0) {}

vector<Point2f> Align::warpBack(const vector<Point2f> &dst_pts) {
    vector<Point2f> src_pts;
    src_pts.reserve(dst_pts.size());
    for (size_t j = 0; j < dst_pts.size(); j++) {
        src_pts.emplace_back(dst_pts[j].x + crop_x_, dst_pts[j].y + crop_y_);
    }
    return src_pts;
}

Mat Align::crop(const Mat &inputImg, const Mat &srcPts, const float paddingW, const float paddingH,
                const int minPadding) {
    if (inputImg.empty() || inputImg.cols <= 0 || inputImg.rows <= 0 ||
        srcPts.empty() || srcPts.rows < 3 || srcPts.cols < 2) {
        return Mat();
    }
    int x0 = srcPts.ptr<float>(0)[0];
    int y0 = srcPts.ptr<float>(0)[1];
    int x2 = srcPts.ptr<float>(2)[0];
    int y2 = srcPts.ptr<float>(2)[1];
    if (x2 < x0 || y2 < y0) {
        return Mat();
    }

    int width = x2 - x0 + 1;
    int height = y2 - y0 + 1;

    int padx = max(paddingW * width, static_cast<float>(minPadding));
    int pady = max(paddingH * height, static_cast<float>(minPadding));

    crop_x_ = max(x0 - padx, 0);
    crop_y_ = max(y0 - pady, 0);
    int end_x = min(x2 + padx, inputImg.cols - 1);
    int end_y = min(y2 + pady, inputImg.rows - 1);

    const int crop_w = (end_x - crop_x_ + 1) & -2;
    const int crop_h = (end_y - crop_y_ + 1) & -2;
    if (crop_w <= 0 || crop_h <= 0 ||
        crop_x_ + crop_w > inputImg.cols || crop_y_ + crop_h > inputImg.rows) {
        return Mat();
    }

    Rect crop_roi(crop_x_, crop_y_, crop_w, crop_h);

    return inputImg(crop_roi);
}

}  // namespace wechat_qrcode
}  // namespace cv
