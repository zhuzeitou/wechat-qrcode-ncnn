// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../../../precomp.hpp"
#include "adaptive_threshold_mean_binarizer.hpp"
#include <new>
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include "porting_eval_hooks.h"
#endif
using zxing::AdaptiveThresholdMeanBinarizer;

namespace {
const int BLOCK_SIZE = 25;
const int Bias = 10;
constexpr size_t kTileWidth = 256;

#if defined(_MSC_VER) || defined(__GNUC__) || defined(__clang__)
#define ZZT_RESTRICT __restrict
#else
#define ZZT_RESTRICT
#endif

void generateGaussianKernel(double* kernel, int kernelSize) {
    double sigma = 0.3 * (((kernelSize - 1) / 2.0) - 1) + 0.8;
    if (sigma < 0.1) sigma = 0.1;

    double sum = 0.0;
    const int center = kernelSize / 2;

    for (int x = 0; x < kernelSize; ++x) {
        double val = std::exp(-0.5 * std::pow((x - center) / sigma, 2));
        kernel[x] = val;
        sum += val;
    }

    for (int x = 0; x < kernelSize; ++x) {
        kernel[x] /= sum;
    }
}

// Each tap supplies a contiguous span of columns. Spans can overlap or repeat
// at the border, but never alias the destination. Keep each pixel's tap order.
template <typename Tap>
void convolveColumns(double* ZZT_RESTRICT dst, size_t count, const double* ZZT_RESTRICT weights,
                     int size, Tap tap) {
    const auto* a = tap(0);
    const auto* b = tap(1);
    const auto* c = tap(2);
    for (size_t x = 0; x < count; ++x)
        dst[x] = a[x] * weights[0] + b[x] * weights[1] + c[x] * weights[2];

    int k = 3;
    for (; k <= size - 4; k += 4) {
        const auto* p0 = tap(k);
        const auto* p1 = tap(k + 1);
        const auto* p2 = tap(k + 2);
        const auto* p3 = tap(k + 3);
        for (size_t x = 0; x < count; ++x) {
            double sum = dst[x] + p0[x] * weights[k];
            sum += p1[x] * weights[k + 1];
            sum += p2[x] * weights[k + 2];
            dst[x] = sum + p3[x] * weights[k + 3];
        }
    }
    if (k < size) {  // Odd kernel: exactly two taps remain.
        const auto* p0 = tap(k);
        const auto* p1 = tap(k + 1);
        for (size_t x = 0; x < count; ++x) {
            const double sum = dst[x] + p0[x] * weights[k];
            dst[x] = sum + p1[x] * weights[k + 1];
        }
    }
}

void blurHorizontalRow(const unsigned char* ZZT_RESTRICT src, double* ZZT_RESTRICT padded,
                       double* ZZT_RESTRICT dst, size_t width, const double* weights, int size) {
    const size_t pad = size / 2;
    std::fill_n(padded, pad, src[0]);
    std::copy_n(src, width, padded + pad);
    std::fill_n(padded + pad + width, pad, src[width - 1]);
    convolveColumns(dst, width, weights, size, [padded](int k) { return padded + k; });
}

#undef ZZT_RESTRICT

void adaptiveThresholdGaussianToBitMatrix(const unsigned char* grayImage,
                                          unsigned char* bitMatrix, int rows, int cols,
                                          int kernelSize, int bias) {
    const int padding = kernelSize / 2;
    const size_t width = cols;
    const int ringRows = std::min(rows, kernelSize);
    const size_t paddedWidth = width + 2 * padding;
    const uint64_t elements = paddedWidth + static_cast<uint64_t>(ringRows) * width + kernelSize;
    if (elements > SIZE_MAX / sizeof(double)) throw std::bad_array_new_length();
    std::unique_ptr<double[]> scratch(new double[static_cast<size_t>(elements)]);
    auto* kernel = scratch.get();
    auto* padded = kernel + kernelSize;
    auto* ring = padded + paddedWidth;
    generateGaussianKernel(kernel, kernelSize);
    const auto row = [=](int sy) { return ring + (sy % ringRows) * width; };

    alignas(32) double blur[kTileWidth];
    int computed = 0;
    for (int y = 0; y < rows; ++y) {
        // The newest horizontal row can only evict one above the live window.
        const int bottom = y + std::min(padding, rows - 1 - y);
        for (; computed <= bottom; ++computed) {
            blurHorizontalRow(grayImage + computed * width, padded, row(computed), width, kernel, kernelSize);
        }

        const auto* src = grayImage + y * width;
        auto* dst = bitMatrix + y * width;
        for (size_t start = 0; start < width; start += kTileWidth) {
            const size_t count = std::min(kTileWidth, width - start);
            // Accumulate bottom to top, including repeated edge rows.
            convolveColumns(blur, count, kernel, kernelSize, [&](int k) {
                const int sy = y + std::clamp(padding - k, -y, rows - 1 - y);
                return row(sy) + start;
            });
            for (size_t x = 0; x < count; ++x)
                dst[start + x] = src[start + x] > blur[x] - bias ? 0 : 1;
        }
    }
}
}  // namespace

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
namespace zzt::qrcode::eval_hooks {

void adaptive_threshold_gaussian(const unsigned char* gray, unsigned char* bit_matrix, int rows, int cols,
                                 int kernel_size, int bias) {
    if (!gray || !bit_matrix || rows <= 0 || cols <= 0 || kernel_size < 3 || (kernel_size % 2) == 0) {
        return;
    }
    adaptiveThresholdGaussianToBitMatrix(gray, bit_matrix, rows, cols, kernel_size, bias);
}

}  // namespace zzt::qrcode::eval_hooks
#endif

AdaptiveThresholdMeanBinarizer::AdaptiveThresholdMeanBinarizer(Ref<LuminanceSource> source)
    : GlobalHistogramBinarizer(source) {}

AdaptiveThresholdMeanBinarizer::~AdaptiveThresholdMeanBinarizer() {}

Ref<Binarizer> AdaptiveThresholdMeanBinarizer::createBinarizer(Ref<LuminanceSource> source) {
    return Ref<Binarizer>(new AdaptiveThresholdMeanBinarizer(source));
}

Ref<BitArray> AdaptiveThresholdMeanBinarizer::getBlackRow(int y, Ref<BitArray> row,
                                                          ErrorHandler& err_handler) {
    // First call binarize image in child class to get matrix0_ and binCache
    if (!matrix0_) {
        binarizeImage(err_handler);
        if (err_handler.ErrCode()) return Ref<BitArray>();
    }

    // Call parent getBlackMatrix to get current matrix
    return Binarizer::getBlackRow(y, row, err_handler);
}

Ref<BitMatrix> AdaptiveThresholdMeanBinarizer::getBlackMatrix(ErrorHandler& err_handler) {
    // First call binarize image in child class to get matrix0_ and binCache
    if (!matrix0_) {
        binarizeImage(err_handler);
        if (err_handler.ErrCode()) return Ref<BitMatrix>();
    }
    return Binarizer::getBlackMatrix(err_handler);
}

int AdaptiveThresholdMeanBinarizer::binarizeImage(ErrorHandler& err_handler) {
    if (width >= BLOCK_SIZE && height >= BLOCK_SIZE) {
        const int window = width / 10;
        const int bs = window + window % 2 - 1;
        if (bs <= 1) {
            err_handler = IllegalArgumentErrorHandler("Adaptive threshold window too small.");
            return -1;
        }

        // A luminance source may materialize a new array on each request.
        const auto gray = getLuminanceSource()->getMatrix();
        if (!gray || static_cast<uint64_t>(gray->size()) < static_cast<uint64_t>(width) * height) {
            err_handler = IllegalArgumentErrorHandler("Incomplete grayscale matrix.");
            return -1;
        }
        Ref<BitMatrix> matrix(new BitMatrix(width, height, err_handler));
        if (err_handler.ErrCode()) return -1;
        const auto* src = reinterpret_cast<const unsigned char*>(gray->data());
        auto* dst = matrix->getPtr();
        adaptiveThresholdGaussianToBitMatrix(src, dst, height, width, bs, Bias);
        if (err_handler.ErrCode()) return -1;
        matrix0_ = matrix;
    } else {
        matrix0_ = GlobalHistogramBinarizer::getBlackMatrix(err_handler);
        if (err_handler.ErrCode()) return 1;
    }
    return 0;
}
