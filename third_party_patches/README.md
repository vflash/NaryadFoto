# Патчи к подмодулю llama.cpp

Пин подмодуля не меняется; правки точечные, каждый — diff-файл здесь.
Применение к чистой копии пина:

    git -C third_party/llama.cpp apply --check ../../third_party_patches/<имя>.patch
    git -C third_party/llama.cpp apply ../../third_party_patches/<имя>.patch

- `mtmd-kleidiai-buft.patch` — веса кодировщика снимка (mmproj) грузятся в
  KleidiAI-буфер вместо обычного CPU-буфера: MUL_MAT'ы кодировщика считаются
  I8MM-ядрами (замер сборки 13 без патча: 71.8 с из 71.9 с на снимок, ~3 GFLOPS).
- `kleidiai-unpacked-fallback.patch` — парный, к буферу из первого патча:
  веса форматов без ядра (f16 `v.patch_embd.weight` у lfm3vl) кладутся «как есть»
  вместо GGML_ASSERT (так падала сборка 8), и_mul_mat_ с ними выполняет общий
  ggml-cpu путь. Плюс лог перед упаковкой каждой веси: после нативного вылета
  (сборка 14) хвост дискового журнала называет последнюю весу-виновницу.
