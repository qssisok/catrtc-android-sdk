cmake_minimum_required(VERSION 3.22.1)
project("catrtc_oboe" LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)
find_library(log-lib log)

add_library(catrtc_oboe SHARED
    cat_oboe_engine.cpp
)

target_link_libraries(catrtc_oboe
    oboe::oboe
    ${log-lib}
)

# SpeexDSP 1.2.1, BSD. Echo filter, spectral preprocessor and float FFT
# from https://downloads.xiph.org/releases/speex/speexdsp-1.2.1.tar.gz
# SHA256 8c777343e4a6399569c72abc38a95b24db56882c83dbdb6c6424a5f4aeb54d3d
# speexdsp_config_types.h uses the Android NDK's stdint types.
# Xiph RNNoise v0.1 with its embedded 48 kHz GRU weights (BSD).
# https://codeload.github.com/xiph/rnnoise/tar.gz/refs/tags/v0.1
# SHA256 488f6d6eb5f021f18e14fd194150b264bd1798b24f3ac8d54a778ab95aebff61
# Vendored C sources, headers, COPYING and AUTHORS. The checked frame
# entry point reports silence bypass without changing model weights.
# Unreachable invalid activation branches fail closed instead of a null write.
add_library(catrtc_echo SHARED
    rnnoise/src/denoise.c
    rnnoise/src/rnn.c
    rnnoise/src/rnn_data.c
    rnnoise/src/pitch.c
    rnnoise/src/kiss_fft.c
    rnnoise/src/celt_lpc.c
    stereo_echo.cpp
    voice_dsp.c
    speexdsp/libspeexdsp/preprocess.c
    speexdsp/libspeexdsp/filterbank.c
    speexdsp/libspeexdsp/mdf.c
    speexdsp/libspeexdsp/fftwrap.c
    speexdsp/libspeexdsp/smallft.c
)
target_compile_definitions(catrtc_echo PRIVATE FLOATING_POINT USE_SMALLFT EXPORT=)
target_include_directories(catrtc_echo PRIVATE speexdsp/include rnnoise/include)
set_target_properties(catrtc_echo PROPERTIES C_VISIBILITY_PRESET hidden POSITION_INDEPENDENT_CODE ON)
target_link_libraries(catrtc_echo m)
