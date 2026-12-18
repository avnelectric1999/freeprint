/*
 * CAPT USB transport for Canon LBP6000-family printers.
 *
 * Transport and command framing are adapted from the GPL-3.0 captdriver project:
 * https://github.com/muxoc/captdriver-lbp6000
 * Copyright (C) 2013 Alexey Galakhov; LBP6000 support includes later contributors.
 * This file is distributed under GPL-3.0-or-later. See the repository LICENSE.
 */
#include <jni.h>
#include <android/log.h>
#include <libusb.h>
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <initializer_list>
#include <memory>
#include <string>
#include <vector>

#define TAG "FreePrintCAPT"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

namespace {
constexpr uint16_t kCanonVid = 0x04a9;
constexpr uint16_t kLbp6000Pid = 0x271a;
constexpr unsigned kUsbTimeoutMs = 15000;
constexpr size_t kMaxCaptReply = 0xffff;

struct CaptEndpoints {
    int interfaceNumber = -1;
    int alternateSetting = 0;
    uint8_t in = 0;
    uint8_t out = 0;
};

static uint16_t le16(const uint8_t *p) {
    return static_cast<uint16_t>(p[0] | (static_cast<uint16_t>(p[1]) << 8));
}

static bool transferAll(libusb_device_handle *handle, uint8_t endpoint,
                        uint8_t *data, size_t length, bool input, std::string &error) {
    size_t offset = 0;
    while (offset < length) {
        const size_t chunkLimit = input ? 0x4000 : 0x1000;
        const int request = static_cast<int>(std::min<size_t>(length - offset, chunkLimit));
        int actual = 0;
        const int rc = libusb_bulk_transfer(handle, endpoint, data + offset, request,
                                            &actual, kUsbTimeoutMs);
        if (rc != 0) {
            error = std::string(input ? "USB bulk read: " : "USB bulk write: ") +
                    libusb_error_name(rc);
            return false;
        }
        if (actual <= 0) {
            error = input ? "USB bulk read returned no data." : "USB bulk write made no progress.";
            return false;
        }
        offset += static_cast<size_t>(actual);
    }
    return true;
}

class CaptSession {
public:
    ~CaptSession() { close(); }

    bool open(int fd) {
        int rc = libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
        if (rc != 0) return fail(std::string("libusb option: ") + libusb_error_name(rc));
        rc = libusb_init(nullptr);
        if (rc != 0) return fail(std::string("libusb_init: ") + libusb_error_name(rc));
        initialised_ = true;

        rc = libusb_wrap_sys_device(nullptr, static_cast<intptr_t>(fd), &handle_);
        if (rc != 0) return fail(std::string("libusb_wrap_sys_device: ") + libusb_error_name(rc));

        libusb_device_descriptor device{};
        rc = libusb_get_device_descriptor(libusb_get_device(handle_), &device);
        if (rc != 0) return fail(std::string("USB descriptor: ") + libusb_error_name(rc));
        if (device.idVendor != kCanonVid || device.idProduct != kLbp6000Pid) {
            char msg[100];
            std::snprintf(msg, sizeof(msg), "Unsupported USB device VID:%04x PID:%04x.", device.idVendor, device.idProduct);
            return fail(msg);
        }

        libusb_config_descriptor *config = nullptr;
        rc = libusb_get_config_descriptor(libusb_get_device(handle_), 0, &config);
        if (rc != 0) return fail(std::string("USB configuration: ") + libusb_error_name(rc));

        bool found = false;
        for (uint8_t i = 0; i < config->bNumInterfaces && !found; ++i) {
            const libusb_interface &iface = config->interface[i];
            for (int a = 0; a < iface.num_altsetting && !found; ++a) {
                const libusb_interface_descriptor &alt = iface.altsetting[a];
                if (alt.bInterfaceClass != 7 || alt.bInterfaceSubClass != 1 ||
                    alt.bInterfaceProtocol != 2) continue;
                CaptEndpoints candidate;
                candidate.interfaceNumber = alt.bInterfaceNumber;
                candidate.alternateSetting = alt.bAlternateSetting;
                for (uint8_t e = 0; e < alt.bNumEndpoints; ++e) {
                    const libusb_endpoint_descriptor &ep = alt.endpoint[e];
                    if ((ep.bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) continue;
                    if ((ep.bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN)
                        candidate.in = ep.bEndpointAddress;
                    else
                        candidate.out = ep.bEndpointAddress;
                }
                if (candidate.in && candidate.out) {
                    endpoints_ = candidate;
                    found = true;
                }
            }
        }
        libusb_free_config_descriptor(config);
        if (!found) return fail("Canon CAPT interface (class 7/subclass 1/protocol 2) with bulk IN/OUT endpoints was not found.");

        rc = libusb_claim_interface(handle_, endpoints_.interfaceNumber);
        if (rc != 0) return fail(std::string("Claim CAPT interface: ") + libusb_error_name(rc));
        claimed_ = true;

        rc = libusb_set_interface_alt_setting(handle_, endpoints_.interfaceNumber,
                                               endpoints_.alternateSetting);
        if (rc != 0) return fail(std::string("Select CAPT alternate setting: ") + libusb_error_name(rc));

        LOGI("CAPT interface %d alt %d, OUT 0x%02x IN 0x%02x",
             endpoints_.interfaceNumber, endpoints_.alternateSetting, endpoints_.out, endpoints_.in);
        return true;
    }

    void close() {
        if (handle_ && claimed_) libusb_release_interface(handle_, endpoints_.interfaceNumber);
        claimed_ = false;
        if (handle_) libusb_close(handle_);
        handle_ = nullptr;
        if (initialised_) libusb_exit(nullptr);
        initialised_ = false;
    }

    bool isOpen() const { return handle_ != nullptr && claimed_; }
    const std::string &error() const { return error_; }

    bool sendCommand(uint16_t command, const std::vector<uint8_t> &payload) {
        if (!isOpen()) return fail("CAPT USB session is not open.");
        if (payload.size() > 0xfffb) return fail("CAPT command payload is too large.");
        std::vector<uint8_t> packet(4 + payload.size());
        packet[0] = static_cast<uint8_t>(command & 0xff);
        packet[1] = static_cast<uint8_t>((command >> 8) & 0xff);
        const uint16_t total = static_cast<uint16_t>(packet.size());
        packet[2] = static_cast<uint8_t>(total & 0xff);
        packet[3] = static_cast<uint8_t>((total >> 8) & 0xff);
        if (!payload.empty()) std::memcpy(packet.data() + 4, payload.data(), payload.size());
        return transferAll(handle_, endpoints_.out, packet.data(), packet.size(), false, error_);
    }

    std::vector<uint8_t> receiveReply(uint16_t command) {
        std::vector<uint8_t> result;
        uint8_t header[6]{};
        if (!transferAll(handle_, endpoints_.in, header, sizeof(header), true, error_)) return result;
        if (le16(header) != command) {
            char msg[128];
            std::snprintf(msg, sizeof(msg), "Unexpected CAPT reply command 0x%04x; expected 0x%04x.",
                          le16(header), command);
            fail(msg);
            return result;
        }
        result.assign(header, header + sizeof(header));

        // CAPT uses a little-endian byte count; some firmware replies encode it as four BCD digits.
        auto bcdLength = [](const uint8_t *p) -> size_t {
            for (int i = 0; i < 2; ++i)
                for (int shift : {4, 0})
                    if (((p[i] >> shift) & 0x0f) > 9) return 0;
            return (((p[1] >> 4) & 0x0f) * 1000) + ((p[1] & 0x0f) * 100) +
                   (((p[0] >> 4) & 0x0f) * 10) + (p[0] & 0x0f);
        };
        for (;;) {
            const size_t declared = le16(header + 2);
            const size_t bcd = bcdLength(header + 2);
            if (declared == result.size() || bcd == result.size()) break;
            if (declared > result.size() && result.size() % 64 == 6) {
                if (declared > kMaxCaptReply) {
                    fail("CAPT reply exceeds the maximum supported size.");
                    return {};
                }
                const size_t oldSize = result.size();
                result.resize(declared);
                if (!transferAll(handle_, endpoints_.in, result.data() + oldSize,
                                 declared - oldSize, true, error_)) return {};
                continue;
            }
            fail("Invalid CAPT reply length or truncated 64-byte response block.");
            return {};
        }
        return result;
    }

    std::vector<uint8_t> sendReceive(uint16_t command, const std::vector<uint8_t> &payload) {
        if (!sendCommand(command, payload)) return {};
        return receiveReply(command);
    }

private:
    bool fail(const std::string &message) {
        error_ = message;
        LOGE("%s", message.c_str());
        return false;
    }

    libusb_device_handle *handle_ = nullptr;
    CaptEndpoints endpoints_{};
    bool initialised_ = false;
    bool claimed_ = false;
    std::string error_;
};

CaptSession *session(jlong value) { return reinterpret_cast<CaptSession *>(value); }
}

extern "C" JNIEXPORT jlong JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeOpen(JNIEnv *, jobject, jint fd) {
    auto *s = new CaptSession();
    if (!s->open(fd)) {
        delete s;
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeIsOpen(JNIEnv *, jobject, jlong handle) {
    return handle != 0 && session(handle)->isOpen();
}

extern "C" JNIEXPORT jstring JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeError(JNIEnv *env, jobject, jlong handle) {
    if (!handle) return env->NewStringUTF("Could not open CAPT USB session.");
    return env->NewStringUTF(session(handle)->error().c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeSend(JNIEnv *env, jobject, jlong handle,
                                                       jint command, jbyteArray payload) {
    if (!handle || command < 0 || command > 0xffff) return JNI_FALSE;
    std::vector<uint8_t> bytes;
    if (payload) {
        const jsize n = env->GetArrayLength(payload);
        bytes.resize(static_cast<size_t>(n));
        if (n) env->GetByteArrayRegion(payload, 0, n, reinterpret_cast<jbyte *>(bytes.data()));
    }
    return session(handle)->sendCommand(static_cast<uint16_t>(command), bytes) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeSendReceive(JNIEnv *env, jobject, jlong handle,
                                                              jint command, jbyteArray payload) {
    if (!handle || command < 0 || command > 0xffff) return nullptr;
    std::vector<uint8_t> bytes;
    if (payload) {
        const jsize n = env->GetArrayLength(payload);
        bytes.resize(static_cast<size_t>(n));
        if (n) env->GetByteArrayRegion(payload, 0, n, reinterpret_cast<jbyte *>(bytes.data()));
    }
    const auto reply = session(handle)->sendReceive(static_cast<uint16_t>(command), bytes);
    if (reply.empty()) return nullptr;
    jbyteArray output = env->NewByteArray(static_cast<jsize>(reply.size()));
    if (output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(reply.size()),
                                        reinterpret_cast<const jbyte *>(reply.data()));
    return output;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeIdentify(JNIEnv *env, jobject, jlong handle) {
    if (!handle) return nullptr;
    const auto reply = session(handle)->sendReceive(0xA1A1, {});
    if (reply.empty()) return nullptr;
    jbyteArray output = env->NewByteArray(static_cast<jsize>(reply.size()));
    if (output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(reply.size()),
                                        reinterpret_cast<const jbyte *>(reply.data()));
    return output;
}

extern "C" JNIEXPORT void JNICALL
Java_crescentric_freeprint_otg_CaptSession_nativeClose(JNIEnv *, jobject, jlong handle) {
    delete session(handle);
}
