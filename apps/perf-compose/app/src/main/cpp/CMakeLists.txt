cmake_minimum_required(VERSION 3.22.1)
project(t3perfspike CXX)
set(CMAKE_CXX_STANDARD 20)

# libhermesvm.so (hermes-android 260318099.0.5) links against libjsi.so, which React Native
# normally ships. The spike has no React Native, so it builds libjsi.so from the jsi sources of
# the same Hermes tag (hermes-v260318099.0.5, vendored under jsi/).
add_library(jsi SHARED jsi/jsi/jsi.cpp)
target_include_directories(jsi PUBLIC jsi)
target_compile_options(jsi PRIVATE -O2 -fexceptions -frtti)

find_package(hermes-engine REQUIRED CONFIG)

add_library(t3perfspike SHARED spike.cpp)
target_compile_options(t3perfspike PRIVATE -O2 -fexceptions -frtti)
target_link_libraries(t3perfspike jsi hermes-engine::hermesvm log)
