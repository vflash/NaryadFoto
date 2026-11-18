cmake_minimum_required(VERSION 3.22.1)
project(naryadai C CXX)

# llama.cpp лежит в репозитории проекта (third_party/llama.cpp),
# закреплён на master 4303cd9 — в нём есть поддержка LiquidAI LFM3-VL.

get_filename_component(LLAMA_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp" ABSOLUTE)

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
# KleidiAI (ARM): tiled-ядра матричных умножений. Эксперимент 2026-11-18:
# с включённым KleidiAI vision-кодировщик на телефоне съел 279 с из 328 с
# замера (на ПК без KleidiAI тот же снимок кодируется 1.6 с). Пробуем без
# него; если замеры станут нормой — оставляем выключенным.
set(GGML_CPU_KLEIDIAI   OFF CACHE BOOL "" FORCE)

add_subdirectory(${LLAMA_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp EXCLUDE_FROM_ALL)

add_library(naryadai SHARED ai_jni.cpp)

target_include_directories(naryadai PRIVATE
    ${LLAMA_ROOT}/include
    ${LLAMA_ROOT}/ggml/include
    ${LLAMA_ROOT}/tools/mtmd
)

target_compile_options(naryadai PRIVATE -O2)
target_link_libraries(naryadai PRIVATE llama mtmd log)
