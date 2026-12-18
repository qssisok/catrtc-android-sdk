cmake_minimum_required(VERSION 3.22.1)
project("catrtc_oboe" LANGUAGES CXX)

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
