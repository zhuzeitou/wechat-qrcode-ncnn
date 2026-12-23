// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../../precomp.hpp"
#include "unicomblock.hpp"

namespace zxing {
UnicomBlock::UnicomBlock(int iMaxHeight, int iMaxWidth)
    : m_iHeight(iMaxHeight), m_iWidth(iMaxWidth), m_bInit(false) {}

UnicomBlock::~UnicomBlock() {}

void UnicomBlock::Init() {
    if (m_bInit) return;
    const size_t pixels = static_cast<size_t>(m_iHeight) * m_iWidth;
    m_vcIndex.resize(pixels);
    m_bInit = true;
}

void UnicomBlock::Reset(Ref<BitMatrix> poImage) {
    m_poImage = poImage;
    if (componentCount_ != 0) std::fill(m_vcIndex.begin(), m_vcIndex.end(), 0u);
    componentCount_ = 0;
    inverted_ = false;
}

void UnicomBlock::ResetInverted(Ref<BitMatrix> poImage) {
    // Complementing all bits preserves the partition, but not query order.
    m_poImage = poImage;
    inverted_ = true;
    invertedCount_ = 0;
}

unsigned int UnicomBlock::componentIndex(int y, int x) {
    const int pos = y * m_iWidth + x;
    if (!m_vcIndex[pos]) Discover(y, x);
    const unsigned int index = m_vcIndex[pos];
    // Any getter is a first touch in inverted polarity too: assign the
    // inverse ID now so its order matches first-access order.
    if (inverted_) {
        ComponentInfo &info = component(index);
        if (!info.inverseId) info.inverseId = ++invertedCount_;
    }
    return index;
}

unsigned short UnicomBlock::GetUnicomBlockIndex(int y, int x) {
    if (y >= m_iHeight || x >= m_iWidth) return 0;
    // Preserve the reader's 16-bit IDs (wrapping at 65536), but never
    // truncate a metadata lookup. In inverted polarity the public ID is
    // the inverse ID; metadata still resolves through the original index.
    const unsigned int index = componentIndex(y, x);
    return static_cast<unsigned short>(inverted_ ? component(index).inverseId : index);
}

int UnicomBlock::GetUnicomBlockSize(int y, int x) {
    if (y >= m_iHeight || x >= m_iWidth) return 0;
    return component(componentIndex(y, x)).count;
}

int UnicomBlock::GetMinPoint(int y, int x, int &iMinY, int &iMinX) {
    if (y >= m_iHeight || x >= m_iWidth) return -1;
    const int point = component(componentIndex(y, x)).minPoint;
    iMinY = point >> 16;
    iMinX = point & 0xFFFF;
    return 0;
}

int UnicomBlock::GetMaxPoint(int y, int x, int &iMaxY, int &iMaxX) {
    if (y >= m_iHeight || x >= m_iWidth) return -1;
    const int point = component(componentIndex(y, x)).maxPoint;
    iMaxY = point >> 16;
    iMaxX = point & 0xFFFF;
    return 0;
}

void UnicomBlock::Discover(int y, int x) {
    if (componentCount_ == pages_.size() * kPageSize) {
        const auto count = std::min(kPageSize, m_vcIndex.size() - componentCount_);
        pages_.push_back(std::unique_ptr<ComponentInfo[]>(new ComponentInfo[count]));
    }
    const unsigned int index = ++componentCount_;

    const int width = m_poImage->getWidth();
    const int height = m_poImage->getHeight();
    const auto* bits = m_poImage->getPtr();
    const bool value = bits[y * width + x] != 0;
    int count = 0;
    int minX = x, minY = y, maxX = x, maxY = y;

    // A run is labelled in full before being pushed. An unlabelled seed
    // therefore belongs to a wholly unlabelled run, even at a branch.
    const auto labelRun = [&](int row, int seed) {
        const auto* pixels = bits + row * width;
        int left = seed, right = seed;
        while (left > 0 && (pixels[left - 1] != 0) == value) --left;
        while (right + 1 < width && (pixels[right + 1] != 0) == value) ++right;
        auto* labels = m_vcIndex.data() + row * m_iWidth;
        std::fill(labels + left, labels + right + 1, index);
        count += right - left + 1;
        minX = std::min(minX, left);
        maxX = std::max(maxX, right);
        minY = std::min(minY, row);
        maxY = std::max(maxY, row);
        liveSpans_.push_back({row, left, right});
        return right;
    };

    labelRun(y, x);
    while (!liveSpans_.empty()) {
        const Span span = liveSpans_.back();
        liveSpans_.pop_back();
        for (int row : {span.y - 1, span.y + 1}) {
            if (row < 0 || row >= height) continue;
            const auto* pixels = bits + row * width;
            const auto* labels = m_vcIndex.data() + row * m_iWidth;
            for (int col = span.x0; col <= span.x1; ++col) {
                if (!labels[col] && (pixels[col] != 0) == value)
                    col = labelRun(row, col);
            }
        }
    }

    // The historical size includes an extra pixel and saturates at 65535.
    component(index) = {std::min(count, 65534) + 1, minY << 16 | minX, maxY << 16 | maxX, 0u};
}
}  // namespace zxing
