// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../../../precomp.hpp"
#include "adaptive_threshold_mean_binarizer.hpp"
#include "simd/gaussian.hpp"
#ifdef ZZT_HAVE_GAUSSIAN_AVX2
#include <cpu.h>
#endif
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include "porting_eval_hooks.h"
#endif
using zxing::AdaptiveThresholdMeanBinarizer;

namespace {
const int BLOCK_SIZE = 25;
const int Bias = 10;

void adaptiveThresholdGaussianToBitMatrix(const unsigned char* grayImage,
                                          unsigned char* bitMatrix, int rows, int cols,
                                          int kernelSize, int bias) {
    namespace gaussian = zzt::qrcode::gaussian;
#ifdef ZZT_HAVE_GAUSSIAN_AVX2
    static const auto filter = ncnn::cpu_support_x86_avx2() ? gaussian::filterAvx2 : gaussian::filter;
    filter(grayImage, bitMatrix, rows, cols, kernelSize, bias);
#else
    gaussian::filter(grayImage, bitMatrix, rows, cols, kernelSize, bias);
#endif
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
