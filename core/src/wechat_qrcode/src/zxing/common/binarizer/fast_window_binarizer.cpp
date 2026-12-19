// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
//
// Modified from ZXing. Copyright ZXing authors.
// Licensed under the Apache License, Version 2.0 (the "License").
#include "../../../precomp.hpp"
#include "fast_window_binarizer.hpp"
#include <memory>
using zxing::FastWindowBinarizer;


namespace {
const int BLOCK_SIZE = 6;
// const int BLOCK_SIZE = 8; // not as good as BLOCK_SIZE = 6
const float WINDOW_FRACTION = 0.13f;

static int min(int a, int b) { return a < b ? a : b; }

static int max(int a, int b) { return a > b ? a : b; }

}  // namespace

FastWindowBinarizer::FastWindowBinarizer(Ref<LuminanceSource> source)
    : GlobalHistogramBinarizer(source) {}

Ref<Binarizer> FastWindowBinarizer::createBinarizer(Ref<LuminanceSource> source) {
    return Ref<Binarizer>(new FastWindowBinarizer(source));
}

/**
 * Calculates the final BitMatrix once for all requests. This could be called
 * once from the constructor instead, but there are some advantages to doing it
 * lazily, such as making profiling easier, and not doing heavy lifting when
 * callers don't expect it.
 */
Ref<BitMatrix> FastWindowBinarizer::getBlackMatrix(ErrorHandler& err_handler) {
    if (!matrix0_) {
        binarizeImage(err_handler);
        if (err_handler.ErrCode()) return Ref<BitMatrix>();
    }

    return Binarizer::getBlackMatrix(err_handler);
}

/**
 * Calculate black row from BitMatrix
 * If BitMatrix has been calculated then just get the row
 * If BitMatrix has not been calculated then call getBlackMatrix first
 */

Ref<BitArray> FastWindowBinarizer::getBlackRow(int y, Ref<BitArray> row,
                                               ErrorHandler& err_handler) {
    if (!matrix0_) {
        binarizeImage(err_handler);
        if (err_handler.ErrCode()) return Ref<BitArray>();
    }
    // Call parent getBlackMatrix to get current matrix
    return Binarizer::getBlackRow(y, row, err_handler);
}

void FastWindowBinarizer::fastIntegral(const unsigned char* inputMatrix,
                                       unsigned int* outputMatrix) {
    // calculate integral of the first line
    outputMatrix[0] = outputMatrix[width + 1] = 0;
    for (int i = 0; i < width; i++) {
        outputMatrix[i + 1] = 0;
        outputMatrix[width + 1 + i + 1] = outputMatrix[width + 1 + i] + inputMatrix[i];
    }
    for (int i = 1; i < height; i++) {
        const unsigned char* psi = inputMatrix + i * width;
        unsigned int* pdi = outputMatrix + (i + 1) * (width + 1);
        // first column of each line
        pdi[0] = 0;
        pdi[1] = psi[0];
        int row_sum = psi[0];
        // other columns
        for (int j = 1; j < width; j++) {
            row_sum += psi[j];
            pdi[j + 1] = pdi[j + 1 - width - 1] + row_sum;
        }
    }
    return;
}

int FastWindowBinarizer::binarizeImage(ErrorHandler& err_handler) {
    LuminanceSource& source = *getLuminanceSource();
    Ref<BitMatrix> matrix(new BitMatrix(width, height, err_handler));
    if (err_handler.ErrCode()) return -1;

    ArrayRef<char> localLuminances = source.getMatrix();

    unsigned char* src = (unsigned char*)localLuminances->data();
    unsigned char* dst = matrix->getPtr();
    fastWindow(src, dst, err_handler);
    if (err_handler.ErrCode()) return -1;

    matrix0_ = matrix;
    return 0;
}

void FastWindowBinarizer::fastWindow(const unsigned char* src, unsigned char* dst,
                                     ErrorHandler& err_handler) {
    int r = (int)(min(width, height) * WINDOW_FRACTION / BLOCK_SIZE / 2 + 1);
    const int NEWH_BLOCK_SIZE = BLOCK_SIZE * r;
    if (height < NEWH_BLOCK_SIZE || width < NEWH_BLOCK_SIZE) {
        GlobalHistogramBinarizer::getBlackMatrix(err_handler);
        return;
    }
    // fastIntegral fills the entire scratch image. The fresh BitMatrix already
    // supplies white pixels for the incomplete blocks at the right and bottom.
    const size_t stride = static_cast<size_t>(width) + 1;
    std::unique_ptr<unsigned int[]> integral(new unsigned int[(height + 1) * stride]);
    fastIntegral(src, integral.get());
    int aw = width / BLOCK_SIZE;
    int ah = height / BLOCK_SIZE;
    for (int ai = 0; ai < ah; ai++) {
        int top = max(0, ((ai - r + 1) * BLOCK_SIZE));
        int bottom = min(height, (ai + r) * BLOCK_SIZE);
        const auto* pt = integral.get() + top * stride;
        const auto* pb = integral.get() + bottom * stride;
        for (int aj = 0; aj < aw; aj++) {
            int left = max(0, (aj - r + 1) * BLOCK_SIZE);
            int right = min(width, (aj + r) * BLOCK_SIZE);
            unsigned int block = pb[right] + pt[left] - pt[right] - pb[left];
            int pixels = (bottom - top) * (right - left);
            int avg = (int)block / pixels;
            for (int bi = ai * BLOCK_SIZE; bi < height && bi < (ai + 1) * BLOCK_SIZE; bi++) {
                const unsigned char* psi = src + bi * width;
                unsigned char* pdi = dst + bi * width;
                for (int bj = aj * BLOCK_SIZE; bj < width && bj < (aj + 1) * BLOCK_SIZE; bj++) {
                    if ((int)psi[bj] < avg)
                        pdi[bj] = 1;
                    else
                        pdi[bj] = 0;
                }
            }
        }
    }
}
