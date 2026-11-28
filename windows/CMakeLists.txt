cmake_minimum_required(VERSION 3.16)
project(WordsHelperWindows CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT DEFINED WORDS_HELPER_VERSION)
  set(WORDS_HELPER_VERSION "1.0.0-beta.1")
endif()

configure_file(
  ${CMAKE_CURRENT_SOURCE_DIR}/include/version.h.in
  ${CMAKE_CURRENT_BINARY_DIR}/generated/version.h
  @ONLY)

# Solver core + shared utilities. Builds on any platform so the tests can
# run in CI and locally without Windows.
add_library(words_helper_solver STATIC
  src/solver.cpp
  src/json.cpp
  src/sha256.cpp
  src/updater.cpp
  src/zip_extract.cpp
  src/detect.cpp
  src/app_flow.cpp
  src/live.cpp)
target_include_directories(words_helper_solver PUBLIC
  ${CMAKE_CURRENT_SOURCE_DIR}/include
  ${CMAKE_CURRENT_SOURCE_DIR}/third_party
  ${CMAKE_CURRENT_BINARY_DIR}/generated)
if(WIN32)
  target_link_libraries(words_helper_solver PUBLIC winhttp)
endif()

# Tests (CTest).
enable_testing()
add_executable(solver_tests
  tests/solver_tests.cpp
  tests/checker.cpp)
target_link_libraries(solver_tests PRIVATE words_helper_solver)
add_test(NAME solver_tests COMMAND solver_tests)

# Offline detection harness + synthetic-fixture detection tests (Stage 2).
add_executable(WordsHelperDetect
  src/detect_cli.cpp
  tests/checker.cpp)
target_link_libraries(WordsHelperDetect PRIVATE words_helper_solver)
target_include_directories(WordsHelperDetect PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/tests)

add_executable(detect_tests tests/detect_tests.cpp)
target_link_libraries(detect_tests PRIVATE words_helper_solver)
add_test(NAME detect_tests COMMAND detect_tests ${CMAKE_CURRENT_SOURCE_DIR}/tests/fixtures)

# App-flow tests (Stage 2 app integration): the detect -> solve path the
# GUI calls, over the synthetic fixtures with the bundled per-game
# dictionaries.
add_executable(app_flow_tests
  tests/app_flow_tests.cpp
  tests/checker.cpp)
target_link_libraries(app_flow_tests PRIVATE words_helper_solver)
target_include_directories(app_flow_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/tests)
add_test(NAME app_flow_tests COMMAND app_flow_tests
  ${CMAKE_CURRENT_SOURCE_DIR}/tests/fixtures
  ${CMAKE_CURRENT_SOURCE_DIR}/../shared/dictionary/nwl2023.txt
  ${CMAKE_CURRENT_SOURCE_DIR}/../shared/dictionary/wwf.txt)

# Updater decision-logic tests (Stage 3): version compare, release
# selection, settings INI helpers, auto-update prompt gating.
add_executable(updater_tests tests/updater_tests.cpp)
target_link_libraries(updater_tests PRIVATE words_helper_solver)
add_test(NAME updater_tests COMMAND updater_tests)

# Live-mode tests (Stage 3): capture/overlay geometry mapping, the
# board change/settle tracker, and the captured-frame conversion fed
# to the detector (byte order + full capture path over the fixtures).
add_executable(live_tests tests/live_tests.cpp)
target_link_libraries(live_tests PRIVATE words_helper_solver)
add_test(NAME live_tests COMMAND live_tests ${CMAKE_CURRENT_SOURCE_DIR}/tests/fixtures)

# Update helper. Portable console executable; the process-wait and
# relaunch steps are Win32-only inside the source.
add_executable(WordsHelperUpdater src/updater_main.cpp)
target_link_libraries(WordsHelperUpdater PRIVATE words_helper_solver)

# Main GUI application (Windows only).
if(WIN32)
  add_executable(WordsHelper WIN32 src/app_main.cpp src/win_live.cpp)
  target_link_libraries(WordsHelper PRIVATE words_helper_solver comdlg32 shell32 msimg32)
  if(MINGW)
    # The app entry point is wWinMain; MinGW needs -municode to find it.
    target_link_options(WordsHelper PRIVATE -municode)
  endif()
  # The app loads its per-game dictionaries (words-scrabble.txt and
  # words-wwf.txt) from next to the executable.
  add_custom_command(TARGET WordsHelper POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
      ${CMAKE_CURRENT_SOURCE_DIR}/../shared/dictionary/nwl2023.txt
      $<TARGET_FILE_DIR:WordsHelper>/words-scrabble.txt
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
      ${CMAKE_CURRENT_SOURCE_DIR}/../shared/dictionary/wwf.txt
      $<TARGET_FILE_DIR:WordsHelper>/words-wwf.txt)
endif()
