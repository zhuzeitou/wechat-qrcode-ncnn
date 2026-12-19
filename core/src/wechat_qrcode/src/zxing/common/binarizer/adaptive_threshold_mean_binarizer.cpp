// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../../../precomp.hpp"
#include "adaptive_threshold_mean_binarizer.hpp"
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include "porting_eval_hooks.h"
#endif
using zxing::AdaptiveThresholdMeanBinarizer;

namespace {
const int BLOCK_SIZE = 25;
const int Bias = 10;
}  // namespace

static std::vector<double> generateGaussianKernel(int kernelSize) {
    double sigma = 0.3 * (((kernelSize - 1) / 2.0) - 1) + 0.8;
    if (sigma < 0.1) sigma = 0.1;

    std::vector<double> kernel(static_cast<size_t>(kernelSize));
    double sum = 0.0;
    const int center = kernelSize / 2;

    for (int x = 0; x < kernelSize; ++x) {
        double val = std::exp(-0.5 * std::pow((x - center) / sigma, 2));
        kernel[static_cast<size_t>(x)] = val;
        sum += val;
    }

    for (int x = 0; x < kernelSize; ++x) {
        kernel[static_cast<size_t>(x)] /= sum;
    }
    return kernel;
}

static void adaptiveThresholdGaussianToBitMatrix(const unsigned char* grayImage,
                                                 unsigned char* bitMatrix,
                                                 int rows,
                                                 int cols,
                                                 int kernelSize,
                                                 int bias) {
    const std::vector<double> kernel = generateGaussianKernel(kernelSize);
    const int padding = kernelSize / 2;
    const size_t row_elems = static_cast<size_t>(cols);
    const size_t total_elems = static_cast<size_t>(rows) * row_elems;

    std::vector<double> padded(row_elems + static_cast<size_t>(2 * padding));
    std::vector<double> blurred_h(total_elems);
    std::vector<double> row_blur(row_elems);

    const double* kernel_ptr = kernel.data();
    double* padded_ptr = padded.data();
    double* blurred_ptr = blurred_h.data();
    double* row_blur_ptr = row_blur.data();

    // Horizontal pass with edge-replicated border padding
    for (int y = 0; y < rows; ++y) {
        const unsigned char* src_row = grayImage + static_cast<size_t>(y) * row_elems;
        double* dst_h = blurred_ptr + static_cast<size_t>(y) * row_elems;

        const double first_val = static_cast<double>(src_row[0]);
        const double last_val = static_cast<double>(src_row[cols - 1]);
        for (int i = 0; i < padding; ++i) {
            padded_ptr[i] = first_val;
        }
        for (int x = 0; x < cols; ++x) {
            padded_ptr[padding + x] = static_cast<double>(src_row[x]);
        }
        for (int i = 0; i < padding; ++i) {
            padded_ptr[padding + cols + i] = last_val;
        }

        for (int x = 0; x < cols; ++x) {
            double sum = 0.0;
            const double* window = padded_ptr + x;
            for (int k = 0; k < kernelSize; ++k) {
                sum += window[k] * kernel_ptr[k];
            }
            dst_h[x] = sum;
        }
    }

    // Vertical pass in row-major order, summing k=0..kernelSize-1 bottom-to-top to match original
    for (int y = 0; y < rows; ++y) {
        std::fill(row_blur_ptr, row_blur_ptr + cols, 0.0);
        for (int k = 0; k < kernelSize; ++k) {
            const int sy = std::clamp(y + padding - k, 0, rows - 1);
            const double w = kernel_ptr[k];
            const double* src_h = blurred_ptr + static_cast<size_t>(sy) * row_elems;
            for (int x = 0; x < cols; ++x) {
                row_blur_ptr[x] += src_h[x] * w;
            }
        }

        const unsigned char* src_row = grayImage + static_cast<size_t>(y) * row_elems;
        unsigned char* dst_row = bitMatrix + static_cast<size_t>(y) * row_elems;
        for (int x = 0; x < cols; ++x) {
            dst_row[x] = (static_cast<double>(src_row[x]) > row_blur_ptr[x] - bias) ? 0 : 1;
        }
    }
}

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
        int bs = width / 10;
        bs = bs + bs % 2 - 1;
        if (!(bs % 2 == 1 && bs > 1)) return -1;
        adaptiveThresholdGaussianToBitMatrix(src, dst, height, width, bs, Bias);
        if (err_handler.ErrCode()) return -1;
        matrix0_ = matrix;
    } else {
        matrix0_ = GlobalHistogramBinarizer::getBlackMatrix(err_handler);
        if (err_handler.ErrCode()) return 1;
    }
    return 0;
}
