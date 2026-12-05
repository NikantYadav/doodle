cmake_minimum_required(VERSION 3.22.1)
project(mwwfrontend LANGUAGES C CXX)

set(MF third_party/microfrontend)
set(MFLIB ${MF}/tensorflow/lite/experimental/microfrontend/lib)

# Source list and FIXED_POINT=16 mirror pymicro-features' setup.py (the library microWakeWord trains with).
set(FRONTEND_SRCS
  ${MFLIB}/kiss_fft_int16.cc ${MFLIB}/fft.cc ${MFLIB}/fft_util.cc
  ${MFLIB}/filterbank.cc ${MFLIB}/filterbank_util.cc
  ${MFLIB}/frontend.cc ${MFLIB}/frontend_util.cc
  ${MFLIB}/log_lut.cc ${MFLIB}/log_scale.cc ${MFLIB}/log_scale_util.cc
  ${MFLIB}/noise_reduction.cc ${MFLIB}/noise_reduction_util.cc
  ${MFLIB}/pcan_gain_control.cc ${MFLIB}/pcan_gain_control_util.cc
  ${MFLIB}/window.cc ${MFLIB}/window_util.cc
  ${MF}/kissfft/kiss_fft.cc ${MF}/kissfft/tools/kiss_fftr.cc
  mww_frontend.cc)

set(CMAKE_CXX_STANDARD 17)

if(ANDROID)
  add_library(mwwfrontend SHARED ${FRONTEND_SRCS} mww_jni.cc)
  target_link_libraries(mwwfrontend log)
else()
  # Host build (used by the offline verification scripts, not by Gradle)
  add_library(mwwfrontend SHARED ${FRONTEND_SRCS})
endif()

target_include_directories(mwwfrontend PRIVATE ${MF} ${MF}/kissfft .)
target_compile_definitions(mwwfrontend PRIVATE FIXED_POINT=16)
target_compile_options(mwwfrontend PRIVATE -O2)
