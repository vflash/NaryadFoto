# НАРЯДФОТО (сборка 39): минимальная замена SPIRV-HeadersConfig.cmake.
# llama.cpp (ggml/src/ggml-vulkan/CMakeLists.txt) требует
#   find_package(SPIRV-Headers CONFIG REQUIRED)
# но пакет KhronosGroup/SPIRV-Headers (заголовки, клонирован в
# third_party/SPIRV-Headers) своего Config-файла не поставляет — только pkg-config.
# Здесь — ровно то, что llama.cpp потом использует: импортный INTERFACE-цель
# SPIRV-Headers::SPIRV-Headers с путём к заголовкам.

if(NOT TARGET SPIRV-Headers::SPIRV-Headers)
    add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)
    set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES
        INTERFACE_INCLUDE_DIRECTORIES "${CMAKE_CURRENT_LIST_DIR}/../SPIRV-Headers/include")
endif()

set(SPIRV-Headers_FOUND TRUE)
