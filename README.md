# НарядФото

Оффлайн-приложение для Android: фотофиксация производственных нарядов-допусков.
**Полный оффлайн** — фото и задания живут только на телефоне, без серверов,
аккаунтов и сетевых разрешений.

Иерархия данных: **Задание** (заголовок + описание) → **наряды** → у каждого
наряда **листы** (сканы страниц наряда) и **фото результата** (показания
приборов и датчиков).

Что именно должна делать система (спецификация поведения, независимо от
реализации) — в [SPEC.md](SPEC.md). Как продолжать разработку (правила для
ИИ-агентов: ведение SPEC, git, сборка, запреты) — в [AGENTS.md](AGENTS.md).

## Структура

- `app/src/main/java/` — Kotlin + Jetpack Compose (экраны), Room (база), хранение фото
- `app/build.gradle.kts` — конфигурация сборки (нативной части больше нет)
- `third_party_patches/` — патчи к llama.cpp из ИИ-эпохи (знание для возврата, SPEC §7)

## Сборка

Требуется: JDK 17, Android SDK (compileSdk 35). Настройки SDK — в локальном
`local.properties` (в git не входит).

```
gradlew.bat assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. Сборка обычная Java/Kotlin,
без NDK и CMake; работает на любых телефонах с Android 8+ (minSdk 26).

## ИИ-распознавание: удалено (сборка 45)

Сборки 24–44 содержали встроенный движок llama.cpp (CPU) + модель
**LiquidAI LFM3-VL-2B-GGUF**: экран «ИИ-модель» скачивал файлы сам (HF,
зеркало hf-mirror.com), распознавание работало локально. Удалено по решению
владельца: на эталонном телефоне (Xiaomi 12T Pro) распознавание снимало
минуты, Vulkan-путь мёртв (UMA Adreno — SIGKILL при выгрузке весов, журналы
21.11). **Как вернуть — SPEC.md §7**: весь код записан в git по тегу `ai-v44`
(коммит ac083b6): cpp/, AiEngine.kt, DownloadService.kt, AiModelScreen.kt,
блоки ViewerScreen/TaskList/AppNav/AppGraph/AppDb, манифест, gradle; пин
подмодуля llama.cpp `4303cd94aed992aef378497b033188f251086591` (объекты
подмодуля после удаления лежат в `.git/modules/third_party/llama.cpp`);
патчи подмодуля — `third_party_patches/*.patch`; CMake-флаги (KleidiAI,
armv8.2-a+dotprod+i8mm+fp16, Vulkan OFF) — в cpp/CMakeLists.txt на теге.

## Важные грабли (не наступать повторно)

1. **CameraX не использовать** — на рабочем телефоне чёрный видоискатель.
   Съёмка через системную камеру (`ACTION_IMAGE_CAPTURE` + FileProvider).
2. `AlertDialog` в Material3 требует `confirmButton` — без него ошибка
   «None of the following candidates is applicable».
3. Версию схемы Room (сейчас 3) не поднимать без миграции:
   `fallbackToDestructiveMigration` снесёт фото. Миграция 2→3 (таблица
   ai_prompts) оставлена намеренно — телефоны со старой схемой должны
   обновляться без потери данных; таблица ai_prompts пока сирота.
4. (ИИ-эпоха) Флаги CMake — только `set(... CACHE BOOL "" FORCE)` в
   CMakeLists.txt; `ai_jni.cpp` написан под C API пина `4303cd94` —
   подмодуль не обновлять на слепой HEAD.
