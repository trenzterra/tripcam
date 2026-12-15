cmake_minimum_required(VERSION 3.22.1)
project(tripcam)
add_library(merge SHARED merge.cpp)
target_link_libraries(merge jnigraphics log)
