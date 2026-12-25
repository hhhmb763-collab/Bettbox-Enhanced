cmake_minimum_required(VERSION 3.22.1)
project(ifaddrsprobe C)

add_library(ifaddrsprobe SHARED ifaddrs_probe.c)
