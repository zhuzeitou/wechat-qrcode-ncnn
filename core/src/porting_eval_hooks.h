#ifndef ZZT_QRCODE_PORTING_EVAL_HOOKS_H
#define ZZT_QRCODE_PORTING_EVAL_HOOKS_H

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include <memory>
#include <vector>
#include "net.h"
#include "simpleocv.h"
#include "detector/ssd_detector.hpp"

namespace cv::wechat_qrcode {
class WeChatQRCode;
}

namespace zzt::qrcode::eval_hooks {
struct DetectorPoolBinding {
    std::shared_ptr<NcnnMemoryPool> shared_pool;
    std::shared_ptr<NcnnMemoryPool> detector_pool;
    std::shared_ptr<NcnnMemoryPool> sr_pool;
};
DetectorPoolBinding detector_pool_binding(const cv::wechat_qrcode::WeChatQRCode& detector);
struct SsdDetection {
    float score;
    float x0, y0, x1, y1;
};

ncnn::Mat ssd_resize_bicubic_gray_u8_to_f32(const unsigned char* src, int src_w, int src_h,
                                           int dst_w, int dst_h);
std::vector<SsdDetection> ssd_forward_from_f32(cv::wechat_qrcode::SSDDetector& detector,
                                               const ncnn::Mat& ncnn_input, int orig_w, int orig_h);
void convert_rgb_to_gray_u8(const unsigned char* rgb, int width, int height, unsigned char* gray);
void adaptive_threshold_gaussian(const unsigned char* gray, unsigned char* bit_matrix,
                                 int rows, int cols, int kernel_size, int bias);
}  // namespace zzt::qrcode::eval_hooks
#endif
#endif
