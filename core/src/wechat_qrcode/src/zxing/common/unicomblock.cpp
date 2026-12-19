// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "../../precomp.hpp"
#include "unicomblock.hpp"

namespace zxing {
short UnicomBlock::SEARCH_POS[4][2] = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
UnicomBlock::UnicomBlock(int iMaxHeight, int iMaxWidth)
    : m_iHeight(iMaxHeight), m_iWidth(iMaxWidth), m_bInit(false) {}

UnicomBlock::~UnicomBlock() {}

void UnicomBlock::Init() {
    if (m_bInit) return;
    const size_t pixels = static_cast<size_t>(m_iHeight) * m_iWidth;
    m_vcIndex.resize(pixels);
    // Only the index needs a sentinel. BFS writes each position before dequeue.
    m_vcQueue.reset(new int[pixels]);
    m_bInit = true;
}

void UnicomBlock::Reset(Ref<BitMatrix> poImage) {
    m_poImage = poImage;
    if (componentCount_ != 0) std::fill(m_vcIndex.begin(), m_vcIndex.end(), 0u);
    componentCount_ = 0;
}

unsigned int UnicomBlock::componentIndex(int y, int x) {
    const int pos = y * m_iWidth + x;
    if (!m_vcIndex[pos]) Bfs(y, x);
    return m_vcIndex[pos];
}

unsigned short UnicomBlock::GetUnicomBlockIndex(int y, int x) {
    if (y >= m_iHeight || x >= m_iWidth) return 0;
    // Preserve the reader's 16-bit IDs, but never truncate a metadata lookup.
    return static_cast<unsigned short>(componentIndex(y, x));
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

void UnicomBlock::Bfs(int y, int x) {
    if (componentCount_ == pages_.size() * kPageSize) {
        const auto count = std::min(kPageSize, m_vcIndex.size() - componentCount_);
        pages_.push_back(std::unique_ptr<ComponentInfo[]>(new ComponentInfo[count]));
    }
    const unsigned int index = ++componentCount_;

    int iFront = 0;
    int iTail = 0;
    int iCount = 1;

    int iMaxX = x, iMaxY = y;
    int iMinX = x, iMinY = y;

    const bool bValue = (m_poImage->get(x, y) != (unsigned char)0);

    m_vcIndex[y * m_iWidth + x] = index;
    m_vcQueue[iTail++] = y << 16 | x;

    while (iFront < iTail) {
        int iNode = m_vcQueue[iFront++];
        int iX = iNode & (0xFFFF);
        int iY = iNode >> 16;
        iMaxX = max(iX, iMaxX);
        iMaxY = max(iY, iMaxY);
        iMinX = min(iX, iMinX);
        iMinY = min(iY, iMinY);

        iCount++;

        for (int i = 0; i < 4; ++i) {
            const int iNextX = iX + SEARCH_POS[i][0], iNextY = iY + SEARCH_POS[i][1];
            const int iPosition = iNextY * m_iWidth + iNextX;

            if (iPosition >= 0 && iPosition < int(m_vcIndex.size()) && 0 == m_vcIndex[iPosition]) {
                if (iNextX < 0 || iNextX >= m_poImage->getWidth() || iNextY < 0 ||
                    iNextY >= m_poImage->getHeight() ||
                    bValue != (m_poImage->get(iNextX, iNextY) != (unsigned char)0))
                    continue;

                m_vcIndex[iPosition] = index;
                m_vcQueue[iTail++] = iNextY << 16 | iNextX;
            }
        }
    }

    if (iCount >= (1 << 16) - 1) iCount = 0xFFFF;

    const int iMinCombine = iMinY << 16 | iMinX;
    const int iMaxCombine = iMaxY << 16 | iMaxX;
    component(index) = {iCount, iMinCombine, iMaxCombine};
}
}  // namespace zxing
