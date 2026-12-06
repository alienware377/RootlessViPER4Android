project(crashlytics-connector LANGUAGES CXX)

add_library( # Sets the name of the library.
        crashlytics-connector

        # Linked into the wrapper, its only user. As a library of its own it
        # carried a second copy of the C++ runtime and the wrapper bound to it.
        STATIC

        # Provides a relative path to your source file(s).
        ${CMAKE_CURRENT_LIST_DIR}/crashlytics.h
        ${CMAKE_CURRENT_LIST_DIR}/Log.h
        ${CMAKE_CURRENT_LIST_DIR}/Log.cpp
        )


find_library( # Sets the name of the path variable.
        log-lib

        # Specifies the name of the NDK library that
        # you want CMake to locate.
        log)

set_target_properties(crashlytics-connector PROPERTIES POSITION_INDEPENDENT_CODE ON)

# The F-Droid build passes NO_CRASHLYTICS to CMake. The sources test it as a
# macro, so it has to reach the compiler.
if(NO_CRASHLYTICS)
    target_compile_definitions(crashlytics-connector PUBLIC NO_CRASHLYTICS)
endif()

target_link_libraries( # Specifies the target library.
        crashlytics-connector

        # Links the target library to the log library
        # included in the NDK.
        ${log-lib})
