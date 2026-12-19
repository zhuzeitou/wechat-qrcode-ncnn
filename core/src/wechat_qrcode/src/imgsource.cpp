// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
//
// Modified from ZXing. Copyright ZXing authors.
// Licensed under the Apache License, Version 2.0 (the "License").
#include "precomp.hpp"
#include "imgsource.hpp"

#include <climits>
#include <cstring>

using zxing::ArrayRef;
using zxing::ByteMatrix;
using zxing::ErrorHandler;
using zxing::LuminanceSource;
using zxing::Ref;
namespace cv {
namespace wechat_qrcode {

namespace {
bool validImage(const unsigned char* pixels, int width, int height) {
    return pixels && width > 0 && height > 0 && width <= INT_MAX / height;
}
}  // namespace

ImgSource::ImgSource(const unsigned char* pixels, int width, int height) : Super(0, 0) {
    if (!validImage(pixels, width, height)) return;

    const auto* src = reinterpret_cast<const char*>(pixels);
    matrix_ = new zxing::Array<char>(src, src + width * height);
    setWidth(width);
    setHeight(height);
}

ImgSource::ImgSource(const unsigned char* pixels, int width, int height, int left, int top,
                     int cropWidth, int cropHeight, ErrorHandler& err_handler)
    : Super(0, 0) {
    if (!validImage(pixels, width, height) || left < 0 || top < 0 || cropWidth <= 0 ||
        cropHeight <= 0 || cropWidth > width - left || cropHeight > height - top) {
        err_handler =
            zxing::IllegalArgumentErrorHandler("Crop rectangle does not fit within image data.");
        return;
    }

    const auto* start = reinterpret_cast<const char*>(pixels) + top * width + left;
    const int area = cropWidth * cropHeight;
    if (cropWidth == width) {
        matrix_ = new zxing::Array<char>(start, start + area);
    } else {
        matrix_ = new zxing::Array<char>();
        auto& values = matrix_->values();
        values.reserve(area);
        for (int y = 0; y < cropHeight; ++y) {
            const char* row = start + y * width;
            values.insert(values.end(), row, row + cropWidth);
        }
    }
    setWidth(cropWidth);
    setHeight(cropHeight);
}

Ref<ImgSource> ImgSource::create(const unsigned char* pixels, int width, int height) {
    return Ref<ImgSource>(new ImgSource(pixels, width, height));
}

Ref<ImgSource> ImgSource::create(const unsigned char* pixels, int width, int height, int left,
                                 int top, int cropWidth, int cropHeight, ErrorHandler& err_handler) {
    return Ref<ImgSource>(
        new ImgSource(pixels, width, height, left, top, cropWidth, cropHeight, err_handler));
}

void ImgSource::reset(const unsigned char* pixels, int width, int height) {
    if (!validImage(pixels, width, height)) {
        matrix_ = ArrayRef<char>();
        setWidth(0);
        setHeight(0);
        return;
    }
    const auto* src = reinterpret_cast<const char*>(pixels);
    if (matrix_) {
        matrix_->values().assign(src, src + width * height);
    } else {
        matrix_ = new zxing::Array<char>(src, src + width * height);
    }
    setWidth(width);
    setHeight(height);
}

ArrayRef<char> ImgSource::getRow(int y, ArrayRef<char> row, ErrorHandler& err_handler) const {
    if (!matrix_ || y < 0 || y >= getHeight()) {
        err_handler = zxing::IllegalArgumentErrorHandler("Requested row is outside the image");
        return ArrayRef<char>();
    }

    const int width = getWidth();
    const char* src = matrix_->data() + y * width;
    if (!row || row->size() < width || row.array_ == matrix_.array_) {
        return ArrayRef<char>(new zxing::Array<char>(src, src + width));
    }
    std::memcpy(row->data(), src, width);
    return row;
}

ArrayRef<char> ImgSource::getMatrix() const { return matrix_; }

bool ImgSource::isCropSupported() const { return true; }

Ref<LuminanceSource> ImgSource::crop(int left, int top, int width, int height,
                                     ErrorHandler& err_handler) const {
    const auto* src = matrix_ ? reinterpret_cast<const unsigned char*>(matrix_->data()) : nullptr;
    auto cropped = create(src, getWidth(), getHeight(), left, top, width, height, err_handler);
    if (err_handler.ErrCode()) return Ref<LuminanceSource>();
    return cropped;
}

bool ImgSource::isRotateSupported() const { return false; }

Ref<LuminanceSource> ImgSource::rotateCounterClockwise(ErrorHandler& err_handler) const {
    err_handler = zxing::IllegalArgumentErrorHandler("Rotation is not supported.");
    return Ref<LuminanceSource>();
}

Ref<ByteMatrix> ImgSource::getByteMatrix() const {
    if (!matrix_ || getWidth() <= 0 || getHeight() <= 0) return Ref<ByteMatrix>();
    return Ref<ByteMatrix>(new ByteMatrix(getWidth(), getHeight(), matrix_));
}
}  // namespace wechat_qrcode
}  // namespace cv