// Android NDK 专用 speex config.h（替代 autotools 生成的 config.h）
#ifndef SPEEX_CONFIG_H
#define SPEEX_CONFIG_H

#define HAVE_CONFIG_H 1

// 库导出可见性
#define EXPORT __attribute__((visibility("default")))

// 默认使用浮点实现（ARM VFP/NEON 均可），同时启用 smallft
#ifndef FIXED_POINT
#  define FLOATING_POINT
#  define USE_SMALLFT
#else
#  define USE_KISS_FFT
#endif

// Speex 版本
#define SPEEX_VERSION "1.2.1"
#define SPEEX_MAJOR_VERSION 1
#define SPEEX_MINOR_VERSION 2
#define SPEEX_MICRO_VERSION 1
#define SPEEX_EXTRA_VERSION ""

#endif
