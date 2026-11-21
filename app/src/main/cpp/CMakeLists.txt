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

# НАРЯДФОТО (сборка 43): Vulkan ВЫКЛЮЧЕН — эксперимент закрыт по договорённости
# («не пойдёт на телефоне — останавливаемся на 38-й»). Итог трёх прогонов на телефоне
# (журналы 21.11 02:12, 02:51, 04:11, 12:34): уровень 3 (все слои на GPU) — молчаливое
# убийство процесса при выгрузке 993 МиБ весов в UMA-буферы Adreno; уровень 2 (только
# кодировщик на GPU) — убийство при выгрузке mmproj, причём уже при 2.2 ГиБ свободной
# памяти: один CPU-путь весов+репака даёт пик RSS 2.2 ГиБ, оверхед Vulkan-драйвера
# сверху добивает процесс. GPU на этом телефоне неживой при любом раскладе.
# Флаг OFF: libnaryadai.so возвращается на ~90 МБ (шейдеров и бэкенда нет), APK ~45 МБ,
# движок не ищет GPU. Вся обвязка ниже (пути FindVulkan, Vulkan-Hpp, SPIRV-Headers,
# host-генератор) остаётся закомментированной как записанный путь сборки 39 — при
# OFF она не выполняется. Лестница уровней в ai_jni.cpp остаётся бездействующей
# (GPU-устройств нет → всегда уровень 1 = проверенный CPU-путь).
set(GGML_VULKAN         OFF CACHE BOOL "" FORCE)
#[[
# НАРЯДФОТО (сборка 39): последняя попытка — Vulkan GPU (согласие пользователя
# получено). CPU-путь упёрся в потолок (сборки 33–38: кодировщик снимка и
# предзаполнение чистые вычисления, ~5 GFLOPS на NEON). В телефоне Adreno;
# llama.cpp умеет Vulkan-бэкенд — компилируем его в APK, а на телефоне движок
# пробует GPU и при неудаче откатывается на CPU (логика и журнал — ai_jni.cpp).
set(GGML_VULKAN         ON  CACHE BOOL "" FORCE)
]]

# Всё нужное для телефонной стороны Vulkan лежит в NDK, но FindVulkan сам эти
# пути не ищет (он заточен под десктопный VULKAN_SDK): glslc — компилятор
# шейдеров GLSL→SPIR-V (работает на сборочной машине), заголовки vulkan/*.h и
# заглушка libvulkan.so (системная, есть с API 24; у нас minSdk 26).
# Задаём все три пути напрямую, иначе find_package(Vulkan REQUIRED) провалится.
if(DEFINED CMAKE_ANDROID_NDK)
    set(_naryad_ndk_host "windows-x86_64")  # сборочная машина — Windows
    set(Vulkan_GLSLC_EXECUTABLE "${CMAKE_ANDROID_NDK}/shader-tools/${_naryad_ndk_host}/glslc.exe"
        CACHE FILEPATH "glslc из NDK" FORCE)
    set(Vulkan_INCLUDE_DIR "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/${_naryad_ndk_host}/sysroot/usr/include"
        CACHE PATH "заголовки vulkan из sysroot NDK" FORCE)
    # Заглушка берётся с API 28, не 26 (minSdk): шайба API 26 содержит только
    # функции Vulkan 1.0, а llama.cpp вызывает напрямую ядро 1.1
    # (vkGetPhysicalDeviceFeatures2) — попытка 6 сборки 39 упала на линковке
    # «undefined symbol: vkGetPhysicalDeviceFeatures2». В платформенном
    # libvulkan.so эти символы есть с Android 9 (API 28); целевой телефон —
    # Android 15, там они заведомо есть.
    set(Vulkan_LIBRARY "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/${_naryad_ndk_host}/sysroot/usr/lib/aarch64-linux-android/28/libvulkan.so"
        CACHE FILEPATH "заглушка libvulkan.so из sysroot NDK (API 28 — там Vulkan 1.1)" FORCE)
endif()

# НАРЯДФОТО (сборка 39): в sysroot NDK лежат только C-заголовки Vulkan, а
# llama.cpp компилирует ggml-vulkan через C++-заголовок vulkan/vulkan.hpp
# (ggml-vulkan-types.h) — попытка 4 сборки 39 упала с «fatal error:
# 'vulkan/vulkan.hpp' file not found». Сгенерированный vulkan.hpp клонирован
# в third_party/Vulkan-Hpp (KhronosGroup/Vulkan-Hpp, tag v1.3.275,
# commit 1a24b015830c116632a0723f3ccfd1f06009ce12): версия подобрана ровно под
# VK_HEADER_VERSION 275 из sysroot NDK, чтобы C++-обёртки и C-структуры
# совпадали. include_directories (не target_*) — путь должен дойти до цели
# ggml-vulkan внутри add_subdirectory, а подмодуль закреплён и правке не подлежит.
include_directories(BEFORE SYSTEM
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/Vulkan-Hpp/include")

# llama.cpp требует find_package(SPIRV-Headers CONFIG REQUIRED), но пакет
# KhronosGroup/SPIRV-Headers (заголовки клонированы в third_party/SPIRV-Headers)
# своего Config-файла не поставляет — даём минимальный сами.
set(SPIRV-Headers_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/spirv-headers-config"
    CACHE PATH "минимальный Config для SPIRV-Headers" FORCE)

# vulkan-shaders-gen — программа-генератор SPIR-V-шейдеров, компилируется и
# запускается НА СБОРОЧНОЙ машине (кросс-сборка: llama.cpp требует отдельный
# host-toolchain). На этой машине нет ни cl, ни gcc, ни clang (VS 2019 пустой)
# — llama.cpp сам бы упал с «Host compiler not found». Указываем portable MinGW
# из tmp_vulkan/ (перескачиваемый, правила папок tmp_).
# ВАЖНО для обряда сборки: подпроект генератора ExternalProject настраивается с
# -GNinja, а ninja в PATH нет (он лежит в SDK: cmake\3.31.6\bin) — CMake ищет
# его ДО чтения toolchain-файла. Поэтому gradlew запускаем с дополненным PATH:
#   PATH="/c/devtools/android-sdk/cmake/3.31.6/bin:$PATH" cmd //c "gradlew.bat assembleDebug"
set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../tmp_vulkan/host-mingw-toolchain.cmake"
    CACHE FILEPATH "host-компилятор для vulkan-shaders-gen" FORCE)

add_subdirectory(${LLAMA_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp EXCLUDE_FROM_ALL)

add_library(naryadai SHARED ai_jni.cpp)

target_include_directories(naryadai PRIVATE
    ${LLAMA_ROOT}/include
    ${LLAMA_ROOT}/ggml/include
    ${LLAMA_ROOT}/tools/mtmd
)

target_compile_options(naryadai PRIVATE -O2)
target_link_libraries(naryadai PRIVATE llama mtmd log)
