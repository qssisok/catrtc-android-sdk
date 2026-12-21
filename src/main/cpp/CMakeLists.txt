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
add_library(catrtc_echo SHARED
    stereo_echo.cpp
    voice_dsp.c
    speexdsp/libspeexdsp/preprocess.c
    speexdsp/libspeexdsp/filterbank.c
    speexdsp/libspeexdsp/mdf.c
    speexdsp/libspeexdsp/fftwrap.c
    speexdsp/libspeexdsp/smallft.c
)
target_compile_definitions(catrtc_echo PRIVATE FLOATING_POINT USE_SMALLFT EXPORT=)
target_include_directories(catrtc_echo PUBLIC speexdsp/include)
set_target_properties(catrtc_echo PROPERTIES C_VISIBILITY_PRESET hidden POSITION_INDEPENDENT_CODE ON)
target_link_libraries(catrtc_echo m)
