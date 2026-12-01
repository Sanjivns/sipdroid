APP_MODULES      := speex_jni bv16_jni silkcommon g722_jni
APP_OPTIM        := release
APP_ABI          := arm64-v8a armeabi-v7a
APP_PLATFORM     := android-21

# Old code: downgrade Clang's new hard errors to warnings.
APP_CFLAGS       += -O3 \
                    -Wno-error=implicit-function-declaration \
                    -Wno-error=implicit-int \
                    -Wno-error=int-conversion \
                    -Wno-error=incompatible-pointer-types

# Android 15 / Play require 16 KB page alignment.
APP_LDFLAGS      += -Wl,-z,max-page-size=16384