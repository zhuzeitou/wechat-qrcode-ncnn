// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <new>

namespace zzt::qrcode::gaussian {
// Both targets compile this kernel. Keep the helpers local so the linker cannot
// substitute a vectorized instantiation into the baseline code path.
namespace {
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

void filter(const unsigned char* grayImage, unsigned char* bitMatrix, int rows, int cols,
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

#ifdef ZZT_HAVE_GAUSSIAN_AVX2
decltype(filter) filterAvx2;
#endif
}  // namespace zzt::qrcode::gaussian
