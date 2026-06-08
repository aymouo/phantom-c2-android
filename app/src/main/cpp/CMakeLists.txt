cmake_minimum_required(VERSION 3.22.1)
project("phantom-native" C CXX)

# ── Sentinel (anti-debug / anti-tamper) ───────────────────────────
add_library(sentinel SHARED
    sentinel.cpp
)
target_include_directories(sentinel PRIVATE .)
target_link_libraries(sentinel android log)

set_target_properties(sentinel PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}
)

# ── Exploit Launcher (in-memory payload execution) ────────────────
add_library(exploit_launcher SHARED
    exploit_launcher.c
)
target_include_directories(exploit_launcher PRIVATE .)
target_link_libraries(exploit_launcher android log dl)

set_target_properties(exploit_launcher PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_LIBRARY_OUTPUT_DIRECTORY}
)
