/**
*******************************************************************************
* Copyright (C) 1996-2006, International Business Machines Corporation and    *
* others. All Rights Reserved.                                                *
*******************************************************************************
*
*
*******************************************************************************
*/
/*
 * (C) Copyright IBM Corp. 2000 - All Rights Reserved
 *  A JNI wrapper to ICU native converter Interface
 * @author: Ram Viswanadha
 */

#define LOG_TAG "NativeConverter"

#include <stdlib.h>
#include <string.h>

#include <memory>
#include <vector>

#include <android/log.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/ScopedLocalRef.h>
#include <nativehelper/ScopedPrimitiveArray.h>
#include <nativehelper/ScopedStringChars.h>
#include <nativehelper/ScopedUtfChars.h>
#include <nativehelper/jni_macros.h>

#include "IcuUtilities.h"
#include "JniConstants.h"
#include "ustrenum.h"
#include "unicode/ucnv.h"
#include "unicode/ucnv_cb.h"
#include "unicode/uniset.h"
#include "unicode/ustring.h"
#include "unicode/utypes.h"

#define NativeConverter_REPORT 0
#define NativeConverter_IGNORE 1
#define NativeConverter_REPLACE 2

#define MAX_REPLACEMENT_LENGTH 32 // equivalent to UCNV_ERROR_BUFFER_LENGTH

struct DecoderCallbackContext {
    UChar replacementChars[MAX_REPLACEMENT_LENGTH];
    size_t replacementCharCount;
    UConverterToUCallback onUnmappableInput;
    UConverterToUCallback onMalformedInput;
};

struct EncoderCallbackContext {
    char replacementBytes[MAX_REPLACEMENT_LENGTH];
    size_t replacementByteCount;
    UConverterFromUCallback onUnmappableInput;
    UConverterFromUCallback onMalformedInput;
};

static UConverter* toUConverter(jlong address) {
    return reinterpret_cast<UConverter*>(static_cast<uintptr_t>(address));
}

static bool collectStandardNames(JNIEnv* env, const char* canonicalName, const char* standard,
                                 std::vector<std::string>& result) {
  UErrorCode status = U_ZERO_ERROR;
  icu::UStringEnumeration e(ucnv_openStandardNames(canonicalName, standard, &status));
  if (maybeThrowIcuException(env, "ucnv_openStandardNames", status)) {
    return false;
  }

  int32_t count = e.count(status);
  if (maybeThrowIcuException(env, "StringEnumeration::count", status)) {
    return false;
  }

  for (int32_t i = 0; i < count; ++i) {
    const icu::UnicodeString* string = e.snext(status);
    if (maybeThrowIcuException(env, "StringEnumeration::snext", status)) {
      return false;
    }
    std::string s;
    string->toUTF8String(s);
    if (s.find_first_of("+,") == std::string::npos) {
      result.push_back(s);
    }
  }

  return true;
}

static const char* getICUCanonicalName(const char* name) {
  UErrorCode error = U_ZERO_ERROR;
  const char* canonicalName = NULL;
  if ((canonicalName = ucnv_getCanonicalName(name, "MIME", &error)) != NULL) {
    return canonicalName;
  } else if ((canonicalName = ucnv_getCanonicalName(name, "IANA", &error)) != NULL) {
    return canonicalName;
  } else if ((canonicalName = ucnv_getCanonicalName(name, "", &error)) != NULL) {
    return canonicalName;
  } else if ((canonicalName = ucnv_getAlias(name, 0, &error)) != NULL) {
    // We have some aliases in the form x-blah .. match those first.
    return canonicalName;
  } else if (strstr(name, "x-") == name) {
    // Check if the converter can be opened with the name given.
    error = U_ZERO_ERROR;
    icu::LocalUConverterPointer cnv(ucnv_open(name + 2, &error));
    if (U_SUCCESS(error)) {
      return name + 2;
    }
  }
  return NULL;
}

// If a charset listed in the IANA Charset Registry is supported by an implementation
// of the Java platform then its canonical name must be the name listed in the registry.
// Many charsets are given more than one name in the registry, in which case the registry
// identifies one of the names as MIME-preferred. If a charset has more than one registry
// name then its canonical name must be the MIME-preferred name and the other names in
// the registry must be valid aliases. If a supported charset is not listed in the IANA
// registry then its canonical name must begin with one of the strings "X-" or "x-".
static jstring getJavaCanonicalName(JNIEnv* env, const char* icuCanonicalName) {
  UErrorCode status = U_ZERO_ERROR;

  // Check to see if this is a well-known MIME or IANA name.
  const char* cName = NULL;
  if ((cName = ucnv_getStandardName(icuCanonicalName, "MIME", &status)) != NULL) {
    return env->NewStringUTF(cName);
  } else if ((cName = ucnv_getStandardName(icuCanonicalName, "IANA", &status)) != NULL) {
    return env->NewStringUTF(cName);
  }

  // Check to see if an alias already exists with "x-" prefix, if yes then
  // make that the canonical name.
  int32_t aliasCount = ucnv_countAliases(icuCanonicalName, &status);
  for (int i = 0; i < aliasCount; ++i) {
    const char* name = ucnv_getAlias(icuCanonicalName, i, &status);
    if (name != NULL && name[0] == 'x' && name[1] == '-') {
      return env->NewStringUTF(name);
    }
  }

  // As a last resort, prepend "x-" to any alias and make that the canonical name.
  status = U_ZERO_ERROR;
  const char* name = ucnv_getStandardName(icuCanonicalName, "UTR22", &status);
  if (name == NULL && strchr(icuCanonicalName, ',') != NULL) {
    name = ucnv_getAlias(icuCanonicalName, 1, &status);
  }
  // If there is no UTR22 canonical name then just return the original name.
  if (name == NULL) {
    name = icuCanonicalName;
  }
  std::unique_ptr<char[]> result(new char[2 + strlen(name) + 1]);
  strcpy(&result[0], "x-");
  strcat(&result[0], name);
  return env->NewStringUTF(&result[0]);
}

// Returns a canonical ICU converter name which may have a version number appended to it, based on
// the normal canonical name. This is used to determine the actual native converter to use (the
// normal unversioned name is used to determine the aliases and the Java name).
static char const * getVersionedIcuCanonicalName(char const * icuCanonicalName) {
  if (strcmp(icuCanonicalName, "UTF-16") == 0) {
    // The ICU UTF-16 converter encodes strings as platform-endian bytes with a BOM. The
    // UTF-16,version=2 one encodes as big-endian with a BOM, as what the Charset javadoc requires.
    return "UTF-16,version=2";
  } else {
    return icuCanonicalName;
  }
}

static jlong NativeConverter_openConverter(JNIEnv* env, jclass, jstring converterName) {
    ScopedUtfChars converterNameChars(env, converterName);
    if (converterNameChars.c_str() == NULL) {
        // Extra debugging check that we do have an exception if the we could not
        // create a string. See b/62612946.
        if (env->ExceptionCheck()) {
            return 0;
        }
        maybeThrowIcuException(env, "openConverter", U_ILLEGAL_ARGUMENT_ERROR);
        return 0;
    }
    UErrorCode status = U_ZERO_ERROR;
    UConverter* cnv = ucnv_open(converterNameChars.c_str(), &status);
    maybeThrowIcuException(env, "ucnv_open", status);
    if (env->ExceptionCheck()) {
        return 0;
    }
    if (cnv == NULL) {
        // Extra debugging exception in case cnv is null but ICU did not report
        // an error. See b/62612946.
        maybeThrowIcuException(env, "openConverter", U_ILLEGAL_ARGUMENT_ERROR);
        return 0;
    }
    return reinterpret_cast<uintptr_t>(cnv);
}

static void NativeConverter_closeConverter(JNIEnv*, jclass, jlong address) {
    ucnv_close(toUConverter(address));
}

static bool shouldCodecThrow(jboolean flush, UErrorCode error) {
    if (flush) {
        return (error != U_BUFFER_OVERFLOW_ERROR && error != U_TRUNCATED_CHAR_FOUND);
    } else {
        return (error != U_BUFFER_OVERFLOW_ERROR && error != U_INVALID_CHAR_FOUND && error != U_ILLEGAL_CHAR_FOUND);
    }
}

// NativeConverter_encode and NativeConverter_decode convert the spans
// source[data[0]..sourceEnd) and target[data[1]..targetEnd) in a single ICU
// call.
//
// Each side is staged independently: non-empty spans up to kStackBufferBytes
// copy only the active slice through a stack buffer via
// Get/Set<Type>ArrayRegion, avoiding ART's full-array native-heap copy for
// movable arrays (under ~12 KiB). Empty [0, 0) spans (such as implFlush()) skip
// JNI array access altogether, and non-zero empty spans skip data copies.
// Larger spans use Get/Release<Type>ArrayElements directly without
// Scoped<Type>ArrayRO's unused 1024-element stack buffer and release unmodified
// targets with JNI_ABORT.
//
// Stack buffers are isolated inside noinline helpers so large calls and error
// paths avoid 4-8 KiB prologue frames and stack-clash probes, and are annotated
// [[clang::uninitialized]] so -ftrivial-auto-var-init=zero does not zero-fill
// unused bytes on every call. Keeping a single ICU call over the full span
// preserves exact results and stateful converter behavior across all paths.
static constexpr size_t kStackBufferBytes = 4096;
static_assert(sizeof(UChar) == sizeof(jchar) && alignof(UChar) == alignof(jchar),
              "UChar and jchar layout mismatch");
static_assert(sizeof(char) == sizeof(jbyte) && alignof(char) == alignof(jbyte),
              "char and jbyte layout mismatch");

// Validates that [start, end) lies within a non-null Java array without signed
// overflow, throwing ArrayIndexOutOfBoundsException on failure.
static bool validateArraySpan(JNIEnv* env, jarray array, jint start, jint end) {
    if (start == 0 && end == 0) {
        // Every non-null Java array has length >= 0, so [0, 0) is always valid.
        // Avoids a GetArrayLength JNI call on empty spans such as implFlush().
        return true;
    }
    const jsize length = env->GetArrayLength(array);
    if (start < 0 || end < start || end > length) {
        jniThrowExceptionFmt(env, "java/lang/ArrayIndexOutOfBoundsException",
                             "length=%d; start=%d; end=%d", length, start, end);
        return false;
    }
    return true;
}

namespace {

struct EncodeTraits {
    using SourceArray = jcharArray;
    using SourceJni = jchar;
    using SourceIcu = UChar;
    using TargetArray = jbyteArray;
    using TargetJni = jbyte;
    using TargetIcu = char;

    static constexpr size_t kMaxStackSource = kStackBufferBytes / sizeof(SourceIcu);
    static constexpr size_t kMaxStackTarget = kStackBufferBytes / sizeof(TargetIcu);
    static constexpr const char* kIcuFuncName = "ucnv_fromUnicode";

    static void getSourceRegion(JNIEnv* env, jcharArray arr, jint start, jint len, jchar* buf) {
        env->GetCharArrayRegion(arr, start, len, buf);
    }
    static jchar* getSourceElements(JNIEnv* env, jcharArray arr) {
        return env->GetCharArrayElements(arr, NULL);
    }
    static void releaseSourceElements(JNIEnv* env, jcharArray arr, jchar* elems, jint mode) {
        env->ReleaseCharArrayElements(arr, elems, mode);
    }

    static void setTargetRegion(JNIEnv* env, jbyteArray arr, jint start, jint len,
                                const jbyte* buf) {
        env->SetByteArrayRegion(arr, start, len, buf);
    }
    static jbyte* getTargetElements(JNIEnv* env, jbyteArray arr) {
        return env->GetByteArrayElements(arr, NULL);
    }
    static void releaseTargetElements(JNIEnv* env, jbyteArray arr, jbyte* elems, jint mode) {
        env->ReleaseByteArrayElements(arr, elems, mode);
    }

    static void convert(UConverter* cnv, char** target, const char* targetLimit,
                        const UChar** source, const UChar* sourceLimit, jboolean flush,
                        UErrorCode* errorCode) {
        ucnv_fromUnicode(cnv, target, targetLimit, source, sourceLimit, NULL,
                         static_cast<UBool>(flush != JNI_FALSE), errorCode);
    }

    // CharsetEncoderICU expects data[1] as an absolute offset in the target array.
    static jint targetOffsetResult(jint targetStart, jint written) {
        return targetStart + written;
    }

    __attribute__((noinline))
    static int8_t getInvalidCount(UConverter* cnv, UErrorCode* minorErrorCode) {
        int8_t count = MAX_REPLACEMENT_LENGTH;
        [[clang::uninitialized]] UChar invalidUChars[MAX_REPLACEMENT_LENGTH];
        ucnv_getInvalidUChars(cnv, invalidUChars, &count, minorErrorCode);
        return count;
    }
};

struct DecodeTraits {
    using SourceArray = jbyteArray;
    using SourceJni = jbyte;
    using SourceIcu = char;
    using TargetArray = jcharArray;
    using TargetJni = jchar;
    using TargetIcu = UChar;

    static constexpr size_t kMaxStackSource = kStackBufferBytes / sizeof(SourceIcu);
    static constexpr size_t kMaxStackTarget = kStackBufferBytes / sizeof(TargetIcu);
    static constexpr const char* kIcuFuncName = "ucnv_toUnicode";

    static void getSourceRegion(JNIEnv* env, jbyteArray arr, jint start, jint len, jbyte* buf) {
        env->GetByteArrayRegion(arr, start, len, buf);
    }
    static jbyte* getSourceElements(JNIEnv* env, jbyteArray arr) {
        return env->GetByteArrayElements(arr, NULL);
    }
    static void releaseSourceElements(JNIEnv* env, jbyteArray arr, jbyte* elems, jint mode) {
        env->ReleaseByteArrayElements(arr, elems, mode);
    }

    static void setTargetRegion(JNIEnv* env, jcharArray arr, jint start, jint len,
                                const jchar* buf) {
        env->SetCharArrayRegion(arr, start, len, buf);
    }
    static jchar* getTargetElements(JNIEnv* env, jcharArray arr) {
        return env->GetCharArrayElements(arr, NULL);
    }
    static void releaseTargetElements(JNIEnv* env, jcharArray arr, jchar* elems, jint mode) {
        env->ReleaseCharArrayElements(arr, elems, mode);
    }

    static void convert(UConverter* cnv, UChar** target, const UChar* targetLimit,
                        const char** source, const char* sourceLimit, jboolean flush,
                        UErrorCode* errorCode) {
        ucnv_toUnicode(cnv, target, targetLimit, source, sourceLimit, NULL,
                       static_cast<UBool>(flush != JNI_FALSE), errorCode);
    }

    // CharsetDecoderICU expects data[1] as a count relative to targetStart.
    static jint targetOffsetResult(jint /*targetStart*/, jint written) {
        return written;
    }

    __attribute__((noinline))
    static int8_t getInvalidCount(UConverter* cnv, UErrorCode* minorErrorCode) {
        int8_t count = MAX_REPLACEMENT_LENGTH;
        [[clang::uninitialized]] char invalidBytes[MAX_REPLACEMENT_LENGTH];
        ucnv_getInvalidChars(cnv, invalidBytes, &count, minorErrorCode);
        return count;
    }
};

// RAII wrapper for Get/Release<Type>ArrayElements on read-only source spans
// exceeding kStackBufferBytes. Avoids Scoped<Type>ArrayRO's unused 1024-element
// inline stack buffer.
template <typename Traits>
class ScopedSourceElements {
  public:
    ScopedSourceElements(JNIEnv* env, typename Traits::SourceArray array)
        : env_(env), array_(array), elements_(NULL) {}

    ScopedSourceElements(const ScopedSourceElements&) = delete;
    ScopedSourceElements& operator=(const ScopedSourceElements&) = delete;

    ~ScopedSourceElements() {
        if (elements_ != NULL) {
            Traits::releaseSourceElements(env_, array_, elements_, JNI_ABORT);
        }
    }

    bool acquire() {
        elements_ = Traits::getSourceElements(env_, array_);
        if (elements_ == NULL) {
            if (!env_->ExceptionCheck()) {
                maybeThrowIcuException(env_, "uSource", U_ILLEGAL_ARGUMENT_ERROR);
            }
            return false;
        }
        return true;
    }

    const typename Traits::SourceIcu* data() const {
        return reinterpret_cast<const typename Traits::SourceIcu*>(elements_);
    }

  private:
    JNIEnv* const env_;
    const typename Traits::SourceArray array_;
    typename Traits::SourceJni* elements_;
};

// RAII wrapper for Get/Release<Type>ArrayElements on target spans exceeding
// kStackBufferBytes. Defaults to JNI_ABORT so unmodified target arrays skip
// copy-back on release; call commit() only when output elements were written.
template <typename Traits>
class ScopedTargetElements {
  public:
    ScopedTargetElements(JNIEnv* env, typename Traits::TargetArray array)
        : env_(env), array_(array), elements_(NULL), release_mode_(JNI_ABORT) {}

    ScopedTargetElements(const ScopedTargetElements&) = delete;
    ScopedTargetElements& operator=(const ScopedTargetElements&) = delete;

    ~ScopedTargetElements() {
        if (elements_ != NULL) {
            Traits::releaseTargetElements(env_, array_, elements_, release_mode_);
        }
    }

    bool acquire() {
        elements_ = Traits::getTargetElements(env_, array_);
        if (elements_ == NULL) {
            if (!env_->ExceptionCheck()) {
                maybeThrowIcuException(env_, "uTarget", U_ILLEGAL_ARGUMENT_ERROR);
            }
            return false;
        }
        return true;
    }

    typename Traits::TargetIcu* data() const {
        return reinterpret_cast<typename Traits::TargetIcu*>(elements_);
    }

    void commit() { release_mode_ = 0; }

  private:
    JNIEnv* const env_;
    const typename Traits::TargetArray array_;
    typename Traits::TargetJni* elements_;
    jint release_mode_;
};

}  // namespace

template <typename Traits>
__attribute__((noinline))
static bool runWithTargetStack(
        JNIEnv* env, UConverter* cnv,
        const typename Traits::SourceIcu* srcBegin, jint sourceLength,
        typename Traits::TargetArray target, jint targetStart, jint targetLength,
        jboolean flush, jint* consumedOut, jint* writtenOut, UErrorCode* errorCode) {
    [[clang::uninitialized]] typename Traits::TargetIcu targetBuf[Traits::kMaxStackTarget];
    const typename Traits::SourceIcu* srcPtr = srcBegin;
    typename Traits::TargetIcu* dstPtr = targetBuf;
    Traits::convert(cnv, &dstPtr, targetBuf + targetLength, &srcPtr, srcBegin + sourceLength,
                    flush, errorCode);
    const jint written = static_cast<jint>(dstPtr - targetBuf);
    if (written > 0) {
        Traits::setTargetRegion(env, target, targetStart, written,
                                reinterpret_cast<const typename Traits::TargetJni*>(targetBuf));
        if (env->ExceptionCheck()) {
            return false;
        }
    }
    *consumedOut = static_cast<jint>(srcPtr - srcBegin);
    *writtenOut = written;
    return true;
}

template <typename Traits>
static bool runWithTarget(
        JNIEnv* env, UConverter* cnv,
        const typename Traits::SourceIcu* srcBegin, jint sourceLength,
        typename Traits::TargetArray target, jint targetStart, jint targetLength,
        jboolean flush, jint* consumedOut, jint* writtenOut, UErrorCode* errorCode) {
    if (targetLength > 0 && static_cast<size_t>(targetLength) <= Traits::kMaxStackTarget) {
        return runWithTargetStack<Traits>(env, cnv, srcBegin, sourceLength, target, targetStart,
                                          targetLength, flush, consumedOut, writtenOut, errorCode);
    }
    typename Traits::TargetIcu emptyTarget = 0;
    ScopedTargetElements<Traits> targetElements(env, target);
    typename Traits::TargetIcu* dstBegin = &emptyTarget;
    if (targetLength > 0) {
        if (!targetElements.acquire()) {
            return false;
        }
        dstBegin = targetElements.data() + targetStart;
    }
    const typename Traits::SourceIcu* srcPtr = srcBegin;
    typename Traits::TargetIcu* dstPtr = dstBegin;
    Traits::convert(cnv, &dstPtr, dstBegin + targetLength, &srcPtr, srcBegin + sourceLength,
                    flush, errorCode);
    const jint written = static_cast<jint>(dstPtr - dstBegin);
    if (written > 0) {
        targetElements.commit();
    }
    *consumedOut = static_cast<jint>(srcPtr - srcBegin);
    *writtenOut = written;
    return true;
}

template <typename Traits>
__attribute__((noinline))
static bool runWithSourceStack(
        JNIEnv* env, UConverter* cnv,
        typename Traits::SourceArray source, jint sourceStart, jint sourceLength,
        typename Traits::TargetArray target, jint targetStart, jint targetLength,
        jboolean flush, jint* consumedOut, jint* writtenOut, UErrorCode* errorCode) {
    [[clang::uninitialized]] typename Traits::SourceIcu sourceBuf[Traits::kMaxStackSource];
    Traits::getSourceRegion(env, source, sourceStart, sourceLength,
                            reinterpret_cast<typename Traits::SourceJni*>(sourceBuf));
    if (env->ExceptionCheck()) {
        return false;
    }
    return runWithTarget<Traits>(env, cnv, sourceBuf, sourceLength, target, targetStart,
                                 targetLength, flush, consumedOut, writtenOut, errorCode);
}

template <typename Traits>
static jint convertArray(JNIEnv* env, jlong address,
                         typename Traits::SourceArray source, jint sourceEnd,
                         typename Traits::TargetArray target, jint targetEnd,
                         jintArray data, jboolean flush) {
    UConverter* cnv = toUConverter(address);
    if (cnv == NULL) {
        maybeThrowIcuException(env, "toUConverter", U_ILLEGAL_ARGUMENT_ERROR);
        return U_ILLEGAL_ARGUMENT_ERROR;
    }
    if (source == NULL) {
        maybeThrowIcuException(env, "uSource", U_ILLEGAL_ARGUMENT_ERROR);
        return U_ILLEGAL_ARGUMENT_ERROR;
    }
    if (target == NULL) {
        maybeThrowIcuException(env, "uTarget", U_ILLEGAL_ARGUMENT_ERROR);
        return U_ILLEGAL_ARGUMENT_ERROR;
    }
    if (data == NULL) {
        maybeThrowIcuException(env, "myData", U_ILLEGAL_ARGUMENT_ERROR);
        return U_ILLEGAL_ARGUMENT_ERROR;
    }

    [[clang::uninitialized]] jint myData[3];
    env->GetIntArrayRegion(data, 0, 3, myData);
    if (env->ExceptionCheck()) {
        return U_ILLEGAL_ARGUMENT_ERROR;
    }
    const jint sourceStart = myData[0];
    const jint targetStart = myData[1];
    if (sourceStart < 0 || sourceEnd < sourceStart) {
        validateArraySpan(env, source, sourceStart, sourceEnd);
        return U_ILLEGAL_ARGUMENT_ERROR;
    }

    const jint sourceLength = sourceEnd - sourceStart;
    const bool stageSourceOnStack =
            sourceLength > 0 && static_cast<size_t>(sourceLength) <= Traits::kMaxStackSource;
    // On the stack-staged source path, Get<Type>ArrayRegion validates
    // sourceEnd <= source.length before ICU runs, saving a GetArrayLength call.
    if (!stageSourceOnStack && !validateArraySpan(env, source, sourceStart, sourceEnd)) {
        return U_ILLEGAL_ARGUMENT_ERROR;
    }
    if (!validateArraySpan(env, target, targetStart, targetEnd)) {
        return U_ILLEGAL_ARGUMENT_ERROR;
    }

    const jint targetLength = targetEnd - targetStart;
    jint consumed = 0;
    jint written = 0;
    UErrorCode errorCode = U_ZERO_ERROR;

    bool ok;
    if (stageSourceOnStack) {
        ok = runWithSourceStack<Traits>(env, cnv, source, sourceStart, sourceLength,
                                        target, targetStart, targetLength, flush,
                                        &consumed, &written, &errorCode);
    } else {
        const typename Traits::SourceIcu emptySource = 0;
        ScopedSourceElements<Traits> sourceElements(env, source);
        const typename Traits::SourceIcu* srcBegin = &emptySource;
        if (sourceLength > 0) {
            if (!sourceElements.acquire()) {
                return U_ILLEGAL_ARGUMENT_ERROR;
            }
            srcBegin = sourceElements.data() + sourceStart;
        }
        ok = runWithTarget<Traits>(env, cnv, srcBegin, sourceLength, target, targetStart,
                                   targetLength, flush, &consumed, &written, &errorCode);
    }
    if (!ok) {
        return U_ILLEGAL_ARGUMENT_ERROR;
    }

    myData[0] = consumed;
    myData[1] = Traits::targetOffsetResult(targetStart, written);

    // If there was an error, count the problematic input units.
    if (errorCode == U_ILLEGAL_CHAR_FOUND || errorCode == U_INVALID_CHAR_FOUND ||
        errorCode == U_TRUNCATED_CHAR_FOUND) {
        UErrorCode minorErrorCode = U_ZERO_ERROR;
        const int8_t invalidCount = Traits::getInvalidCount(cnv, &minorErrorCode);
        if (U_SUCCESS(minorErrorCode)) {
            myData[2] = invalidCount;
        }
    }
    env->SetIntArrayRegion(data, 0, 3, myData);
    if (env->ExceptionCheck()) {
        return U_ILLEGAL_ARGUMENT_ERROR;
    }

    // Managed code handles some cases; throw all other errors.
    if (shouldCodecThrow(flush, errorCode)) {
        maybeThrowIcuException(env, Traits::kIcuFuncName, errorCode);
    }
    return errorCode;
}

static jint NativeConverter_encode(JNIEnv* env, jclass, jlong address,
        jcharArray source, jint sourceEnd, jbyteArray target, jint targetEnd,
        jintArray data, jboolean flush) {
    return convertArray<EncodeTraits>(
            env, address, source, sourceEnd, target, targetEnd, data, flush);
}

static jint NativeConverter_decode(JNIEnv* env, jclass, jlong address,
        jbyteArray source, jint sourceEnd, jcharArray target, jint targetEnd,
        jintArray data, jboolean flush) {
    return convertArray<DecodeTraits>(
            env, address, source, sourceEnd, target, targetEnd, data, flush);
}

static void NativeConverter_resetByteToChar(JNIEnv*, jclass, jlong address) {
    UConverter* cnv = toUConverter(address);
    if (cnv) {
        ucnv_resetToUnicode(cnv);
    }
}

static void NativeConverter_resetCharToByte(JNIEnv*, jclass, jlong address) {
    UConverter* cnv = toUConverter(address);
    if (cnv) {
        ucnv_resetFromUnicode(cnv);
    }
}

static jint NativeConverter_getMaxBytesPerChar(JNIEnv*, jclass, jlong address) {
    UConverter* cnv = toUConverter(address);
    return (cnv != NULL) ? ucnv_getMaxCharSize(cnv) : -1;
}

static jfloat NativeConverter_getAveBytesPerChar(JNIEnv*, jclass, jlong address) {
    UConverter* cnv = toUConverter(address);
    return (cnv != NULL) ? ((ucnv_getMaxCharSize(cnv) + ucnv_getMinCharSize(cnv)) / 2.0) : -1;
}

static jobjectArray NativeConverter_getAvailableCharsetNames(JNIEnv* env, jclass) {
    int32_t num = ucnv_countAvailable();
    jobjectArray result = env->NewObjectArray(num, JniConstants::GetStringClass(env), NULL);
    if (result == NULL) {
        return NULL;
    }
    for (int i = 0; i < num; ++i) {
        const char* name = ucnv_getAvailableName(i);
        ScopedLocalRef<jstring> javaCanonicalName(env, getJavaCanonicalName(env, name));
        if (javaCanonicalName.get() == NULL) {
            return NULL;
        }
        env->SetObjectArrayElement(result, i, javaCanonicalName.get());
        if (env->ExceptionCheck()) {
            return NULL;
        }
    }
    return result;
}

static void CHARSET_ENCODER_CALLBACK(const void* rawContext, UConverterFromUnicodeArgs* args,
        const UChar* codeUnits, int32_t length, UChar32 codePoint, UConverterCallbackReason reason,
        UErrorCode* status) {
    if (!rawContext) {
        return;
    }
    const EncoderCallbackContext* ctx = reinterpret_cast<const EncoderCallbackContext*>(rawContext);
    switch(reason) {
    case UCNV_UNASSIGNED:
        ctx->onUnmappableInput(ctx, args, codeUnits, length, codePoint, reason, status);
        return;
    case UCNV_ILLEGAL:
    case UCNV_IRREGULAR:
        ctx->onMalformedInput(ctx, args, codeUnits, length, codePoint, reason, status);
        return;
    case UCNV_CLOSE:
        delete ctx;
        return;
    default:
        *status = U_ILLEGAL_ARGUMENT_ERROR;
        return;
    }
}

static void encoderReplaceCallback(const void* rawContext,
        UConverterFromUnicodeArgs* fromArgs, const UChar*, int32_t, UChar32,
        UConverterCallbackReason, UErrorCode * err) {
    if (rawContext == NULL) {
        return;
    }
    const EncoderCallbackContext* context = reinterpret_cast<const EncoderCallbackContext*>(rawContext);
    *err = U_ZERO_ERROR;
    ucnv_cbFromUWriteBytes(fromArgs, context->replacementBytes, context->replacementByteCount, 0, err);
}

static UConverterFromUCallback getFromUCallback(int32_t mode) {
    switch(mode) {
    case NativeConverter_IGNORE: return UCNV_FROM_U_CALLBACK_SKIP;
    case NativeConverter_REPLACE: return encoderReplaceCallback;
    case NativeConverter_REPORT: return UCNV_FROM_U_CALLBACK_STOP;
    }
    abort();
}

static void NativeConverter_setCallbackEncode(JNIEnv* env, jclass, jlong address,
        jint onMalformedInput, jint onUnmappableInput, jbyteArray javaReplacement) {
    UConverter* cnv = toUConverter(address);
    if (cnv == NULL) {
        maybeThrowIcuException(env, "toUConverter", U_ILLEGAL_ARGUMENT_ERROR);
        return;
    }

    UConverterFromUCallback oldCallback = NULL;
    const void* oldCallbackContext = NULL;
    ucnv_getFromUCallBack(cnv, &oldCallback, const_cast<const void**>(&oldCallbackContext));

    EncoderCallbackContext* callbackContext = const_cast<EncoderCallbackContext*>(
            reinterpret_cast<const EncoderCallbackContext*>(oldCallbackContext));
    // Hold the reference to any new callbackContext we create in a unique_ptr
    // so that the default behavior is to collect it automatically if we exit
    // early.
    std::unique_ptr<EncoderCallbackContext> callbackContextDeleter;
    if (callbackContext == NULL) {
        callbackContext = new EncoderCallbackContext;
        callbackContextDeleter.reset(callbackContext);
    }

    callbackContext->onMalformedInput = getFromUCallback(onMalformedInput);
    callbackContext->onUnmappableInput = getFromUCallback(onUnmappableInput);

    ScopedByteArrayRO replacementBytes(env, javaReplacement);
    if (replacementBytes.get() == NULL
            || replacementBytes.size() > sizeof(callbackContext->replacementBytes)) {
        maybeThrowIcuException(env, "replacementBytes", U_ILLEGAL_ARGUMENT_ERROR);
        return;
    }
    memcpy(callbackContext->replacementBytes, replacementBytes.get(), replacementBytes.size());
    callbackContext->replacementByteCount = replacementBytes.size();

    UErrorCode errorCode = U_ZERO_ERROR;
    ucnv_setFromUCallBack(cnv, CHARSET_ENCODER_CALLBACK, callbackContext, NULL, NULL, &errorCode);
    // Iff callbackContextDeleter holds a reference to a callbackContext we can
    // prevent it being automatically deleted here as responsibility for deletion
    // has passed to the code that closes the NativeConverter.
    callbackContextDeleter.release();
    maybeThrowIcuException(env, "ucnv_setFromUCallBack", errorCode);
}

static void decoderIgnoreCallback(const void*, UConverterToUnicodeArgs*, const char*, int32_t, UConverterCallbackReason, UErrorCode* err) {
    // The icu4c UCNV_FROM_U_CALLBACK_SKIP callback requires that the context is NULL, which is
    // never true for us.
    *err = U_ZERO_ERROR;
}

static void decoderReplaceCallback(const void* rawContext,
        UConverterToUnicodeArgs* toArgs, const char*, int32_t, UConverterCallbackReason,
        UErrorCode* err) {
    if (!rawContext) {
        return;
    }
    const DecoderCallbackContext* context = reinterpret_cast<const DecoderCallbackContext*>(rawContext);
    *err = U_ZERO_ERROR;
    ucnv_cbToUWriteUChars(toArgs,context->replacementChars, context->replacementCharCount, 0, err);
}

static UConverterToUCallback getToUCallback(int32_t mode) {
    switch (mode) {
    case NativeConverter_IGNORE: return decoderIgnoreCallback;
    case NativeConverter_REPLACE: return decoderReplaceCallback;
    case NativeConverter_REPORT: return UCNV_TO_U_CALLBACK_STOP;
    }
    abort();
}

static void CHARSET_DECODER_CALLBACK(const void* rawContext, UConverterToUnicodeArgs* args,
        const char* codeUnits, int32_t length,
        UConverterCallbackReason reason, UErrorCode* status) {
    if (!rawContext) {
        return;
    }
    const DecoderCallbackContext* ctx = reinterpret_cast<const DecoderCallbackContext*>(rawContext);
    switch(reason) {
    case UCNV_UNASSIGNED:
        ctx->onUnmappableInput(ctx, args, codeUnits, length, reason, status);
        return;
    case UCNV_ILLEGAL:
    case UCNV_IRREGULAR:
        ctx->onMalformedInput(ctx, args, codeUnits, length, reason, status);
        return;
    case UCNV_CLOSE:
        delete ctx;
        return;
    default:
        *status = U_ILLEGAL_ARGUMENT_ERROR;
        return;
    }
}

static void NativeConverter_setCallbackDecode(JNIEnv* env, jclass, jlong address,
        jint onMalformedInput, jint onUnmappableInput, jstring javaReplacement) {
    UConverter* cnv = toUConverter(address);
    if (cnv == NULL) {
        maybeThrowIcuException(env, "toConverter", U_ILLEGAL_ARGUMENT_ERROR);
        return;
    }

    UConverterToUCallback oldCallback;
    const void* oldCallbackContext;
    ucnv_getToUCallBack(cnv, &oldCallback, &oldCallbackContext);

    DecoderCallbackContext* callbackContext = const_cast<DecoderCallbackContext*>(
            reinterpret_cast<const DecoderCallbackContext*>(oldCallbackContext));
    // Hold the reference to any new callbackContext we create in a unique_ptr
    // so that the default behavior is to collect it automatically if we exit
    // early.
    std::unique_ptr<DecoderCallbackContext> callbackContextDeleter;
    if (callbackContext == NULL) {
        callbackContext = new DecoderCallbackContext;
        callbackContextDeleter.reset(callbackContext);
    }

    callbackContext->onMalformedInput = getToUCallback(onMalformedInput);
    callbackContext->onUnmappableInput = getToUCallback(onUnmappableInput);

    ScopedStringChars replacement(env, javaReplacement);
    if (replacement.get() == NULL
                || replacement.size() > sizeof(callbackContext->replacementChars) / sizeof(UChar)) {
        maybeThrowIcuException(env, "replacement", U_ILLEGAL_ARGUMENT_ERROR);
        return;
    }
    u_strncpy(callbackContext->replacementChars, reinterpret_cast<const UChar*>(replacement.get()), replacement.size());
    callbackContext->replacementCharCount = replacement.size();

    UErrorCode errorCode = U_ZERO_ERROR;
    ucnv_setToUCallBack(cnv, CHARSET_DECODER_CALLBACK, callbackContext, NULL, NULL, &errorCode);
    // Iff callbackContextDeleter holds a reference to a callbackContext we can
    // prevent it being automatically deleted here as responsibility for deletion
    // has passed to the code that closes the NativeConverter.
    callbackContextDeleter.release();
    maybeThrowIcuException(env, "ucnv_setToUCallBack", errorCode);
}

static jfloat NativeConverter_getAveCharsPerByte(JNIEnv* env, jclass, jlong handle) {
    return (1 / (jfloat) NativeConverter_getMaxBytesPerChar(env, NULL, handle));
}

static jbyteArray NativeConverter_getSubstitutionBytes(JNIEnv* env, jclass, jlong address) {
    UConverter* cnv = toUConverter(address);
    if (cnv == NULL) {
        return NULL;
    }
    UErrorCode status = U_ZERO_ERROR;
    char replacementBytes[MAX_REPLACEMENT_LENGTH];
    int8_t len = sizeof(replacementBytes);
    ucnv_getSubstChars(cnv, replacementBytes, &len, &status);
    if (!U_SUCCESS(status)) {
        return env->NewByteArray(0);
    }
    jbyteArray result = env->NewByteArray(len);
    if (result == NULL) {
        return NULL;
    }
    env->SetByteArrayRegion(result, 0, len, reinterpret_cast<jbyte*>(replacementBytes));
    return result;
}

static jboolean NativeConverter_contains(JNIEnv* env, jclass, jstring name1, jstring name2) {
    ScopedUtfChars name1Chars(env, name1);
    if (name1Chars.c_str() == NULL) {
        return JNI_FALSE;
    }
    ScopedUtfChars name2Chars(env, name2);
    if (name2Chars.c_str() == NULL) {
        return JNI_FALSE;
    }

    UErrorCode errorCode = U_ZERO_ERROR;
    icu::LocalUConverterPointer converter1(ucnv_open(name1Chars.c_str(), &errorCode));
    icu::UnicodeSet set1;
    ucnv_getUnicodeSet(&*converter1, set1.toUSet(), UCNV_ROUNDTRIP_SET, &errorCode);

    icu::LocalUConverterPointer converter2(ucnv_open(name2Chars.c_str(), &errorCode));
    icu::UnicodeSet set2;
    ucnv_getUnicodeSet(&*converter2, set2.toUSet(), UCNV_ROUNDTRIP_SET, &errorCode);

    return U_SUCCESS(errorCode) && set1.containsAll(set2);
}

static jobject NativeConverter_charsetForName(JNIEnv* env, jclass, jstring charsetName) {
    ScopedUtfChars charsetNameChars(env, charsetName);
    if (charsetNameChars.c_str() == NULL) {
        return NULL;
    }

    // Get ICU's canonical name for this charset.
    const char* icuCanonicalName = getICUCanonicalName(charsetNameChars.c_str());
    if (icuCanonicalName == NULL) {
        return NULL;
    }

    // Get Java's canonical name for this charset.
    jstring javaCanonicalName = getJavaCanonicalName(env, icuCanonicalName);
    if (env->ExceptionCheck()) {
        return NULL;
    }

    // Check that this charset is supported.
    {
        // ICU doesn't offer any "isSupported", so we just open and immediately close.
        UErrorCode error = U_ZERO_ERROR;
        icu::LocalUConverterPointer cnv(ucnv_open(icuCanonicalName, &error));
        if (!U_SUCCESS(error)) {
            return NULL;
        }
    }

    // Get the aliases for this charset.
    std::vector<std::string> aliases;
    if (!collectStandardNames(env, icuCanonicalName, "IANA", aliases)) {
        return NULL;
    }
    if (!collectStandardNames(env, icuCanonicalName, "MIME", aliases)) {
        return NULL;
    }
    if (!collectStandardNames(env, icuCanonicalName, "JAVA", aliases)) {
        return NULL;
    }
    if (!collectStandardNames(env, icuCanonicalName, "WINDOWS", aliases)) {
        return NULL;
    }

    jobjectArray javaAliases =
        env->NewObjectArray(aliases.size(), JniConstants::GetStringClass(env), NULL);
    if (javaAliases == NULL) {
        return NULL;
    }
    for (size_t i = 0; i < aliases.size(); ++i) {
        ScopedLocalRef<jstring> s(env, env->NewStringUTF(aliases[i].c_str()));
        if (env->ExceptionCheck()) {
            return NULL;
        }
        env->SetObjectArrayElement(javaAliases, i, s.get());
        if (env->ExceptionCheck()) {
            return NULL;
        }
    }

    // Construct the CharsetICU object.
    static jmethodID charsetConstructor = env->GetMethodID(JniConstants::GetCharsetICUClass(env), "<init>",
            "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V");
    if (env->ExceptionCheck()) {
        return NULL;
    }

    char const * versionedIcuCanonicalName = getVersionedIcuCanonicalName(icuCanonicalName);
    jstring versionedIcuCanonicalNameStr = env->NewStringUTF(versionedIcuCanonicalName);
    if (env->ExceptionCheck()) {
        return NULL;
    }

    return env->NewObject(JniConstants::GetCharsetICUClass(env), charsetConstructor,
            javaCanonicalName, versionedIcuCanonicalNameStr, javaAliases);
}

static void FreeNativeConverter(void *converter) {
    ucnv_close(reinterpret_cast<UConverter*>(converter));
}

static jlong NativeConverter_getNativeFinalizer(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(&FreeNativeConverter);
}

static JNINativeMethod gMethods[] = {
    NATIVE_METHOD(NativeConverter, charsetForName, "(Ljava/lang/String;)Ljava/nio/charset/Charset;"),
    NATIVE_METHOD(NativeConverter, closeConverter, "(J)V"),
    NATIVE_METHOD(NativeConverter, contains, "(Ljava/lang/String;Ljava/lang/String;)Z"),
    NATIVE_METHOD(NativeConverter, decode, "(J[BI[CI[IZ)I"),
    NATIVE_METHOD(NativeConverter, encode, "(J[CI[BI[IZ)I"),
    NATIVE_METHOD(NativeConverter, getAvailableCharsetNames, "()[Ljava/lang/String;"),
    NATIVE_METHOD(NativeConverter, getAveBytesPerChar, "(J)F"),
    NATIVE_METHOD(NativeConverter, getAveCharsPerByte, "(J)F"),
    NATIVE_METHOD(NativeConverter, getMaxBytesPerChar, "(J)I"),
    NATIVE_METHOD(NativeConverter, getSubstitutionBytes, "(J)[B"),
    NATIVE_METHOD(NativeConverter, openConverter, "(Ljava/lang/String;)J"),
    NATIVE_METHOD(NativeConverter, resetByteToChar, "(J)V"),
    NATIVE_METHOD(NativeConverter, resetCharToByte, "(J)V"),
    NATIVE_METHOD(NativeConverter, setCallbackDecode, "(JIILjava/lang/String;)V"),
    NATIVE_METHOD(NativeConverter, setCallbackEncode, "(JII[B)V"),
    NATIVE_METHOD(NativeConverter, getNativeFinalizer, "()J"),
};
void register_com_android_icu_util_charset_NativeConverter(JNIEnv* env) {
    jniRegisterNativeMethods(env, "com/android/icu/charset/NativeConverter", gMethods, NELEM(gMethods));
}
