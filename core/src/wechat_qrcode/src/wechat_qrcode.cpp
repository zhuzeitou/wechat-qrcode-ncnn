// This file is part of OpenCV project.
// It is subject to the license terms in the LICENSE file found in the top-level directory
// of this distribution and at http://opencv.org/license.html.
//
// Tencent is pleased to support the open source community by making WeChat QRCode available.
// Copyright (C) 2020 THL A29 Limited, a Tencent company. All rights reserved.
#include "precomp.hpp"
#include "opencv2/wechat_qrcode.hpp"
#include "decodermgr.hpp"
#include "inference_profile.h"
#include "ncnn_pool_allocator.h"
#include "detector/align.hpp"
#include "detector/ssd_detector.hpp"
#include "scale/super_scale.hpp"
#include "zxing/result.hpp"

#ifdef ZZT_QRCODE_ENABLE_MODEL_FALLBACK_TEST
static unsigned int model_init_fail_mask;

void zzt_qrcode_test_set_model_init_fail_mask(unsigned int mask) {
    model_init_fail_mask = mask;
}
#endif

template <typename Model>
static bool initialize_model(Model& model, [[maybe_unused]] unsigned int bit) {
#ifdef ZZT_QRCODE_ENABLE_MODEL_FALLBACK_TEST
    if (model_init_fail_mask & bit) {
        static constexpr unsigned char corrupt[4] = {};
        return model.init(corrupt, sizeof(corrupt), corrupt, sizeof(corrupt)) == 0;
    }
#endif
    return model.init() == 0;
}

namespace cv {
namespace wechat_qrcode {
class WeChatQRCode::Impl {
public:
    Impl() {}
    ~Impl() {}
    /**
     * @brief detect QR codes from the given image
     *
     * @param img supports grayscale or color (BGR) image.
     * @return vector<Mat> detected QR code bounding boxes.
     */
    std::vector<Mat> detect(const Mat& img);
    /**
     * @brief decode QR codes from detected points
     *
     * @param img supports grayscale or color (BGR) image.
     * @param candidate_points detected points. we name it "candidate points" which means no
     * all the qrcode can be decoded.
     * @param points succussfully decoded qrcode with bounding box points.
     * @return vector<string>
     */
    std::vector<std::string> decode(const Mat& img,
                                    const std::vector<Mat>& candidate_points,
                                    std::vector<Mat>& points);
    int applyDetector(const Mat& img, std::vector<Mat>& points);
    Mat cropObj(const Mat& img, const Mat& point, Align& aligner);
    std::vector<float> getScaleList(const int width, const int height);
    std::shared_ptr<zzt::qrcode::NcnnMemoryPool> memory_pool_ = std::make_shared<zzt::qrcode::NcnnMemoryPool>();
    std::shared_ptr<SSDDetector> detector_;
    std::shared_ptr<SuperScale> super_resolution_model_;
    bool use_nn_detector_, use_nn_sr_;
    float scaleFactor = -1.f;
};

WeChatQRCode::WeChatQRCode() {
    p = make_shared<WeChatQRCode::Impl>();

    // initialize detector model
    {
        p->detector_ = make_shared<SSDDetector>(p->memory_pool_);
        p->use_nn_detector_ = initialize_model(*p->detector_, 1);
        if (!p->use_nn_detector_) p->detector_.reset();
    }

    // initialize super_resolution_model
    // it could also support non model weights by cubic resizing
    // so, we initialize it first.
    {
        p->super_resolution_model_ = make_shared<SuperScale>(p->memory_pool_);
        p->use_nn_sr_ = initialize_model(*p->super_resolution_model_, 2);
    }
}

bool WeChatQRCode::isNNDetectorLoaded() const {
    return p && p->use_nn_detector_;
}

bool WeChatQRCode::isNNSuperResolutionLoaded() const {
    return p && p->use_nn_sr_;
}

vector<string> WeChatQRCode::detectAndDecode(cv::Mat &img, std::vector<cv::Mat> &points) {
    points.clear();
    if (img.empty() || img.cols <= 20 || img.rows <= 20) {
        return vector<string>();  // image data is not enough for providing reliable results
    }
    Mat input_img;
    int incn = img.channels();
    if (incn == 3 || incn == 4) {
        ZZT_PROFILE_STAGE(prep_ns);
        input_img.create(img.rows, img.cols, CV_8UC1);
        if (input_img.empty()) {
            return vector<string>();
        }
        const size_t total_pixels = static_cast<size_t>(img.rows) * static_cast<size_t>(img.cols);
        const unsigned char* src = img.data;
        unsigned char* dst = input_img.data;
        for (size_t i = 0; i < total_pixels; ++i) {
            const unsigned char* px = src + i * static_cast<size_t>(incn);
            dst[i] = static_cast<unsigned char>((static_cast<unsigned int>(px[2]) * 77u +
                                                 static_cast<unsigned int>(px[1]) * 150u +
                                                 static_cast<unsigned int>(px[0]) * 29u) >> 8);
        }
    } else if (incn == 1) {
        input_img = img;
    } else {
        return vector<string>();
    }
    auto candidate_points = p->detect(input_img);
    return p->decode(input_img, candidate_points, points);
}

void WeChatQRCode::setScaleFactor(float _scaleFactor) {
    if (_scaleFactor > 0 && _scaleFactor <= 1.f)
        p->scaleFactor = _scaleFactor;
    else
        p->scaleFactor = -1.f;
};

float WeChatQRCode::getScaleFactor() {
    return p->scaleFactor;
};

#ifdef ZZT_ENABLE_INFERENCE_PROFILING
namespace {
namespace profile = zzt::qrcode::profile;

// Events keep their original ordinal even if the smaller candidate table fills up.
class CandidateTrace {
    profile::Profile* p_ = profile::active_profile();
    zzt_qrcode_profile_candidate_t* candidate_ = nullptr;
    uint32_t ordinal_ = 0;
    profile::Clock::time_point scale_start_;
    uint64_t scale_ns_ = 0;
    uint64_t zxing_before_ = 0;
    uint32_t attempts_before_ = 0;

public:
    CandidateTrace(const Align& aligner, const Mat& image, bool nn) {
        if (!p_) return;
        ordinal_ = p_->candidate_trace_count + p_->candidate_trace_dropped;
        if (ordinal_ >= ZZT_PROFILE_MAX_CANDIDATES) {
            ++p_->candidate_trace_dropped;
            return;
        }
        candidate_ = &p_->candidates[p_->candidate_trace_count++];
        candidate_->crop_x = nn ? aligner.cropX() : 0;
        candidate_->crop_y = nn ? aligner.cropY() : 0;
        candidate_->crop_width = image.cols;
        candidate_->crop_height = image.rows;
        candidate_->used_nn_detector = nn;
        candidate_->winning_binarizer = -1;
    }

    void beginScale() {
        if (!p_) return;
        if (candidate_ && candidate_->scale_attempts < 255) ++candidate_->scale_attempts;
        scale_start_ = profile::Clock::now();
    }

    void endScale() {
        if (!p_) return;
        scale_ns_ = profile::elapsed_ns(scale_start_);
        attempts_before_ = p_->binarizer_attempts;
        zxing_before_ = p_->zxing_ns;
    }

    void decoded(float scale, const Mat& image, int8_t winner, size_t count) {
        if (!p_) return;
        if (candidate_ && winner >= 0) {
            candidate_->decoded = 1;
            candidate_->winning_scale = scale;
            candidate_->winning_binarizer = winner;
        }
        if (p_->scale_event_count == ZZT_PROFILE_MAX_SCALE_EVENTS) {
            ++p_->scale_event_dropped;
            return;
        }
        auto& event = p_->scale_events[p_->scale_event_count++];
        event.candidate_index = static_cast<uint16_t>(std::min(ordinal_, 0xffffu));
        event.scale_mode = profile::last_scale_mode();
        event.binarizer_attempts = static_cast<uint8_t>(std::min(p_->binarizer_attempts - attempts_before_, 255u));
        event.winning_binarizer = winner;
        event.decoded_count = static_cast<uint8_t>(std::min<size_t>(count, 255));
        event.scale = scale;
        event.scaled_width = image.cols;
        event.scaled_height = image.rows;
        event.scale_or_sr_ns = scale_ns_;
        event.zxing_ns = p_->zxing_ns - zxing_before_;
    }
};
}  // namespace
#endif

vector<string> WeChatQRCode::Impl::decode(const Mat& img,
                                          const vector<Mat>& candidate_points,
                                          vector<Mat>& points) {
    if (candidate_points.size() == 0) {
        return vector<string>();
    }
    vector<string> decode_results;
    vector<vector<Point2f>> check_points;
    for (const auto& point : candidate_points) {
        Mat cropped_img;
        Align aligner;
        if (use_nn_detector_) {
            ZZT_PROFILE_STAGE(crop_ns);
            cropped_img = cropObj(img, point, aligner);
            if (!cropped_img.empty())
                ZZT_PROFILE_ADD(crop_pixels, static_cast<uint64_t>(cropped_img.cols) * cropped_img.rows);
        } else {
            cropped_img = img;
        }
        if (cropped_img.empty()) {
            continue;
        }
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
        CandidateTrace trace(aligner, cropped_img, use_nn_detector_);
#endif
        // scale_list contains different scale ratios
        auto scale_list = getScaleList(cropped_img.cols, cropped_img.rows);
        for (auto cur_scale : scale_list) {
            ZZT_PROFILE_INC(scale_attempts);
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
            trace.beginScale();
#endif
            Mat scaled_img =
                super_resolution_model_->processImageScale(cropped_img, cur_scale, use_nn_sr_);
            if (scaled_img.empty()) {
                continue;
            }
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
            trace.endScale();
            int8_t winner = -1;
#endif
            vector<string> candidate_results;
            vector<vector<Point2f>> zxing_points;
            int ret;
            {
                ZZT_PROFILE_STAGE(zxing_ns);
                ZZT_PROFILE_INC(zxing_calls);
                DecoderMgr decodemgr;
                ret = decodemgr.decodeImage(scaled_img, use_nn_detector_, candidate_results, zxing_points);
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
                if (ret == 0) winner = static_cast<int8_t>(decodemgr.lastBinarizer());
#endif
            }
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
            trace.decoded(cur_scale, scaled_img, winner, std::min(candidate_results.size(), zxing_points.size()));
#endif
            if (ret == 0) {
                ZZT_PROFILE_STAGE(result_ns);
                const size_t decoded_count = std::min(candidate_results.size(), zxing_points.size());
                for (size_t i = 0; i < decoded_count; ++i) {
                    vector<Point2f> points_qr = zxing_points[i];
                    for (auto&& pt: points_qr) {
                        pt.x /= cur_scale;
                        pt.y /= cur_scale;
                    }

                    if (use_nn_detector_)
                        points_qr = aligner.warpBack(points_qr);

                    // Try to find duplicate QR codes by finder patterns [BL, TL, TR]
                    size_t duplicate_index = check_points.size();
                    const float eps = 10.f;
                    for (size_t idx = 0; idx < check_points.size(); ++idx) {
                        const auto& tmp_points = check_points[idx];
                        if (tmp_points.empty() || points_qr.empty()) {
                            continue;
                        }
                        size_t compare_count = 0;
                        if (tmp_points.size() >= 3 && points_qr.size() >= 3) {
                            compare_count = 3;
                        } else if (tmp_points.size() == points_qr.size()) {
                            compare_count = tmp_points.size();
                        } else {
                            continue;
                        }
                        bool all_close = true;
                        for (size_t j = 0; j < compare_count; ++j) {
                            if (std::abs(tmp_points[j].x - points_qr[j].x) >= eps ||
                                std::abs(tmp_points[j].y - points_qr[j].y) >= eps) {
                                all_close = false;
                                break;
                            }
                        }
                        if (all_close) {
                            duplicate_index = idx;
                            break;
                        }
                    }
                    auto make_points_mat = [](const vector<Point2f>& pts) {
                        const int num_points = static_cast<int>(pts.size());
                        Mat mat(num_points, 2, CV_32FC1);
                        for (int j = 0; j < num_points; ++j) {
                            mat.ptr<float>(j)[0] = pts[j].x;
                            mat.ptr<float>(j)[1] = pts[j].y;
                        }
                        return mat;
                    };
                    if (duplicate_index == check_points.size()) {
                        points.push_back(make_points_mat(points_qr));
                        decode_results.push_back(std::move(candidate_results[i]));
                        check_points.push_back(std::move(points_qr));
                    } else if (points_qr.size() > check_points[duplicate_index].size()) {
                        points[duplicate_index] = make_points_mat(points_qr);
                        decode_results[duplicate_index] = std::move(candidate_results[i]);
                        check_points[duplicate_index] = std::move(points_qr);
                    }
                }
                break;
            }
        }
    }

    return decode_results;
}

vector<Mat> WeChatQRCode::Impl::detect(const Mat& img) {
    auto points = vector<Mat>();

    if (use_nn_detector_) {
        // use cnn detector
        auto ret = applyDetector(img, points);
    } else {
        auto width = img.cols, height = img.rows;
        // if there is no detector, use the full image as input
        auto point = Mat(4, 2, CV_32FC1);
        point.ptr<float>(0)[0] = 0;
        point.ptr<float>(0)[1] = 0;
        point.ptr<float>(1)[0] = width - 1;
        point.ptr<float>(1)[1] = 0;
        point.ptr<float>(2)[0] = width - 1;
        point.ptr<float>(2)[1] = height - 1;
        point.ptr<float>(3)[0] = 0;
        point.ptr<float>(3)[1] = height - 1;
        points.push_back(point);
    }
    return points;
}

int WeChatQRCode::Impl::applyDetector(const Mat& img, vector<Mat>& points) {
    int img_w = img.cols;
    int img_h = img.rows;
    if (img_w <= 0 || img_h <= 0) {
        return -1;
    }

    const double targetArea = 400.0 * 400.0;
    const double imgArea = static_cast<double>(img_w) * static_cast<double>(img_h);
    // hard code input size
    const float tmpScaleFactor =
        scaleFactor == -1.f ? static_cast<float>(std::min(1.0, std::sqrt(targetArea / imgArea))) : scaleFactor;
    int detect_width = std::max(1, static_cast<int>(img_w * tmpScaleFactor));
    int detect_height = std::max(1, static_cast<int>(img_h * tmpScaleFactor));

    points = detector_->forward(img, detect_width, detect_height);

    return 0;
}

Mat WeChatQRCode::Impl::cropObj(const Mat& img, const Mat& point, Align& aligner) {
    // make some padding to boost the qrcode details recall.
    float padding_w = 0.1f, padding_h = 0.1f;
    auto min_padding = 15;
    auto cropped = aligner.crop(img, point, padding_w, padding_h, min_padding);
    return cropped;
}

// empirical rules
vector<float> WeChatQRCode::Impl::getScaleList(const int width, const int height) {
    if (width < 320 || height < 320) return {1.0, 2.0, 0.5};
    if (width < 640 && height < 640) return {1.0, 0.5};
    return {0.5, 1.0};
}
}  // namespace wechat_qrcode
}  // namespace cv

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
namespace zzt::qrcode::eval_hooks {
DetectorPoolBinding detector_pool_binding(const cv::wechat_qrcode::WeChatQRCode& detector) {
    const auto& impl = *detector.p;
    return {impl.memory_pool_, impl.detector_ ? impl.detector_->memoryPool() : nullptr,
            impl.super_resolution_model_->memoryPool()};
}
}  // namespace zzt::qrcode::eval_hooks
#endif
