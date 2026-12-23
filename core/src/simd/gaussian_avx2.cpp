// Fusing a multiply with the next tap's addition can flip a threshold bit.
#if defined(__clang__)
#pragma clang fp contract(off)
#elif defined(_MSC_VER)
#pragma fp_contract(off)
#endif
#include "gaussian.hpp"

namespace zzt::qrcode::gaussian {
void filterAvx2(const unsigned char* gray, unsigned char* bits, int rows, int cols,
                int kernelSize, int bias) {
    filter(gray, bits, rows, cols, kernelSize, bias);
}
}  // namespace zzt::qrcode::gaussian
