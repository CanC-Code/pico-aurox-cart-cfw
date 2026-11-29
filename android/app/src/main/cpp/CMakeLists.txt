cmake_minimum_required(VERSION 3.22.1)
project("n64p_jni" LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

add_library(n64p_jni SHARED
  n64p_jni.cpp
)

target_include_directories(n64p_jni PRIVATE
  ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../shared/include
)

find_library(log-lib log)

target_link_libraries(n64p_jni PRIVATE
  ${log-lib}
)
