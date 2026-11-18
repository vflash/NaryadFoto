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
  вместо GGML_ASSERT (так падала сборка 8), и _mul_mat_ с ними выполняет общий
  ggml-cpu путь; планировщику такие узлы тоже разрешает (без этого сборки 14–17
  молча падали в GGML_ASSERT(*cur_backend_id != -1) в ggml-backend.cpp на тёплом
  прогоне mmproj). Плюс лог перед упаковкой каждой веси: после нативного вылета
  (сборка 14) хвост дискового журнала называет последнюю весу-виновницу.
