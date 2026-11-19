cmake_minimum_required(VERSION 3.22.1)
project(naryadai C CXX)

# llama.cpp лежит в репозитории проекта (third_party/llama.cpp),
# закреплён на master 4303cd9 — в нём есть поддержка LiquidAI LFM3-VL.

get_filename_component(LLAMA_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp" ABSOLUTE)

# gradlew передаёт -DNARYAD_VERSION_CODE=26 — до CMake это доходит как
# кэш-переменная, здесь преобразуем её в define компилятора: ai_jni.cpp
# помечает номером сборки заголовок каждого прогона журнала (без номера прогоны
# старого и нового APK в одном журнале неотличимы — 19.11 прислали отчёт со
# старой сборки).
if(DEFINED NARYAD_VERSION_CODE)
    add_compile_definitions(NARYAD_VERSION_CODE=${NARYAD_VERSION_CODE})
endif()

set(BUILD_SHARED_LIBS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD    ON  CACHE BOOL "" FORCE)
set(LLAMA_LLGUIDANCE    OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS    OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO          OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP         OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE         OFF CACHE BOOL "" FORCE)
# скорость: в этой версии llama.cpp подбор ARM-инструкций на ходу есть только
# для десктопа (GGML_CPU_ALL_VARIANTS), на Android решают флаги компиляции.
# Без dotprod/i8MM квантованные слои считаются в разы медленнее, а целевой
# телефон (Snapdragon 8+ Gen 1 и все флагманы 2019+) эти инструкции имеет.
# Ровно поэтому AiEngine перед загрузкой модели проверяет их наличие в телефоне.
# +fp16 добавлен вручную: 8+ Gen 1 умеет полное fp16, без флага ggml считает
# fp16-помощники (квантование активаций в кодировщике) медленными путями.
set(GGML_CPU_ARM_ARCH   "armv8.2-a+dotprod+i8mm+fp16" CACHE STRING "" FORCE)
# KleidiAI (ARM): целочисленные ядра матричных умножений, переупаковка весов
# делается один раз при загрузке модели (kleidiai.cpp, set_tensor). Эксперименты
# 2026-11-18: без приковки ядер KleidiAI дал 279 с кодировщика, без KleidiAI
# и с плохой приковкой — 946 с, без KleidiAI и с правильной приковкой — 63 с.
# Смысл вернуть: эти ядра заточены именно под большие ARM-ядра, с приковкой
# они должны быть быстрее обычных NEON-умножений ggml.
set(GGML_CPU_KLEIDIAI   ON  CACHE BOOL "" FORCE)

add_subdirectory(${LLAMA_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp EXCLUDE_FROM_ALL)

add_library(naryadai SHARED ai_jni.cpp)

target_include_directories(naryadai PRIVATE
    ${LLAMA_ROOT}/include
    ${LLAMA_ROOT}/ggml/include
    ${LLAMA_ROOT}/tools/mtmd
)

target_compile_options(naryadai PRIVATE -O2)
target_link_libraries(naryadai PRIVATE llama mtmd log)
