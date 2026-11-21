// JNI-прослойка оффлайн-ИИ для «НарядФото»: llama.cpp + LFM3-VL (GGUF, CPU).
// Java-класс: ru.zavod.naryadfoto.AiEngine

#include <jni.h>
#include <android/log.h>

#include <dlfcn.h>
#include <link.h>  // dl_iterate_phdr — базовые адреса либ для разбора вылета
#include <sched.h>

#include <fcntl.h>
#include <signal.h>
#include <sys/mman.h>  // mincore — «страница в памяти?», системный вызов, безопасен во время вылета
#include <sys/stat.h>  // stat — размеры файлов весов для ворот памяти GPU-попытки (сборка 40)
#include <unistd.h>
#include <ucontext.h>  // регистры в момент сигнала (PC/LR) для разбора вылета

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdlib>  // atoi/atol — разбор метки уровня GPU (сборка 40)
#include <cstring>
#include <cmath>
#include <cstdio>
#include <ctime>
#include <exception>
#include <mutex>
#include <thread>
#include <string>
#include <unordered_map>
#include <vector>

#include "ggml.h"
#include "ggml-backend.h"
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "NaryadAI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Номер сборки приходит из build.gradle.kts (-DNARYAD_VERSION_CODE=NN).
// Зачем: журнал на телефоне один файл на все прогоны и переустановки APK, а
// заголовки прогонов были одинаковые — 19.11 прислали отчёт со старой сборки,
// и отличить её от новой удалось только по поведению кода. Теперь каждая
// строка «запуск» несёт номер сборки.
#ifndef NARYAD_VERSION_CODE
#define NARYAD_VERSION_CODE "?"
#endif
#define NARYAD_STR2(x) #x
#define NARYAD_STR(x) NARYAD_STR2(x)
#define NARYAD_BUILD NARYAD_STR(NARYAD_VERSION_CODE)

namespace {

// журнал движка: без adb logcat недоступен владельцу, поэтому каждую строку
// движка (llama/ggml/mtmd — там kleidiai сообщает, какие ядра ускорения он
// выбрал) дублируем в кольцевой буфер и отдаём Kotlin для копирования
std::mutex g_log_mtx;
std::vector<std::string> g_engine_log;

// зачем журнал на диске: нативный вылет (GGML_ASSERT, сигнал) убивает процесс вместе
// с буфером в памяти — после такого вылета владельцу снимать нечего (сборка 14 падала
// при загрузке mmproj, и журнал не собрать). Каждую строку дублируем в engine.log;
// обработчик сигналов дописывает туда же строку о самом вылете.
char g_journal_path[512] = {0};

// fd журнала держим открытым: запись одной строкой через write() не требует
// памяти, а fopen+fputs требуют — в сборке 18 сообщение GGML_ASSERT не попало
// на диск именно поэтому (куча к моменту вылета уже кончилась), хотя обработчик
// сигналов с его сырым write() строку о вылете записать успел
int g_journal_fd = -1;

// маленькое целое в шестнадцатеричную строку без malloc/printf — безопасно из обработчика
int fmt_hex(unsigned long long v, char * buf) {
    static const char xd[] = "0123456789abcdef";
    char tmp[17]; int t = 0, n = 0;
    buf[n++] = '0'; buf[n++] = 'x';
    do { tmp[t++] = xd[v & 15]; v >>= 4; } while (v);
    while (t) buf[n++] = tmp[--t];
    buf[n++] = '\n';
    return n;
}

// сборка 19 показала: вылет 15/18/19 — не OOM (MemAvailable был 2,3 ГБ) и не assert
// движка (когда срабатывает GGML_ASSERT, наш колбэк пишет строку «СБОЙ ПРОВЕРКИ»
// сырым write() — в 19 её не было). PC и LR при этом в одном модуле и в 48 байтах
// друг от друга — значит abort() позвала системная libc изнутри себя: проверка
// стека (stack protector), форт-проверка memcpy или испорченная куча (Scudo).
// Чтобы назвать место, в журнал пируем стек «библиотека+0xсмещение» — на десктопе
// по нему восстановим исходную строку через addr2line по нашей же отладочной .so
struct lib_base {
    char name[48];
    unsigned long long base;  // куда загрузчик отобразил библиотеку
    unsigned long long size;  // сколько адресов занимает
};
lib_base g_libs[24];  // сборка 40: место под драйверные либы (libvulkan, Adreno) —
                      // вылет 39-й сборки, похоже, внутри драйвера, и его адрес надо
                      // расшифровывать именем драйверной либы, а не молчать
int g_nlibs = 0;
size_t (*g_unw_backtrace)(void ** , size_t) = nullptr;  // раскрутка стека из bionic (Android 13+)

// сборка 40: прежний обработчик SIGSEGV (ART/debuggerd) — свой обработчик пишет дамп
// только явно нативным вылетам, остальные молча возвращают сигнал системе
struct sigaction g_prev_segv;
bool g_segv_prev_installed = false;

int record_lib_cb(struct dl_phdr_info * info, size_t /*size*/, void * /*data*/) {
    const char * name = info->dlpi_name;
    if (!name || !name[0]) return 0;
    const char * bn = strrchr(name, '/');
    bn = bn ? bn + 1 : name;
    // сборка 40: к своим либам добавляем Vulkan-драйвер: молчаливый вылет 39-й сборки
    // (SIGSEGV раньше не перехватывался) мог встать в драйвере Adreno — адрес вылета
    // должен расшифровываться именем драйверной либы
    const bool keep = strcmp(bn, "libnaryadai.so") == 0 || strcmp(bn, "libc.so") == 0 ||
                      strcmp(bn, "libart.so") == 0 || strcmp(bn, "libvulkan.so") == 0 ||
                      strncmp(bn, "libadreno", 9) == 0 || strncmp(bn, "libllvm", 7) == 0;
    if (!keep) return 0;
    for (int i = 0; i < g_nlibs; ++i)
        if (strcmp(g_libs[i].name, bn) == 0) return 0;  // повторный вызов не дублирует
    if (g_nlibs >= (int) (sizeof(g_libs) / sizeof(g_libs[0]))) return 0;
    lib_base & lb = g_libs[g_nlibs++];
    strncpy(lb.name, bn, sizeof(lb.name) - 1);
    lb.name[sizeof(lb.name) - 1] = 0;
    lb.base = (unsigned long long) info->dlpi_addr;
    unsigned long long top = 0;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_LOAD) {
            unsigned long long e = (unsigned long long) info->dlpi_phdr[i].p_vaddr +
                                   info->dlpi_phdr[i].p_memsz;
            if (e > top) top = e;
        }
    }
    lb.size = top;
    return 0;
}

void record_lib_bases() {
    // вызываем при старте (не в обработчике сигнала): dl_iterate_phdr берёт блокировку
    // загрузчика, а в момент вылета она может принадлежать упавшему потоку — тогда
    // обработчик сигнала встал бы мёртвым замком
    dl_iterate_phdr(record_lib_cb, nullptr);
    g_unw_backtrace = (size_t (*) (void **, size_t)) dlsym(RTLD_DEFAULT, "unw_backtrace");
}

// адрес в журнал: сырой шестнадцатеричный плюс, если попадает в записанную либу,
// расшифровка «имя+0xсмещение» — ровно то, что подаём addr2line на десктопе
void journal_addr_fd(int fd, const char * label, unsigned long long addr) {
    if (label[0]) (void)!write(fd, label, strlen(label));
    char hex[24];
    (void)!write(fd, hex, fmt_hex(addr, hex));
    for (int i = 0; i < g_nlibs; ++i) {
        if (addr >= g_libs[i].base && addr - g_libs[i].base < g_libs[i].size) {
            static const char eq[] = "   = ";
            (void)!write(fd, eq, sizeof(eq) - 1);
            (void)!write(fd, g_libs[i].name, strlen(g_libs[i].name));
            static const char pl[] = "+0x";
            (void)!write(fd, pl, sizeof(pl) - 1);
            (void)!write(fd, hex, fmt_hex(addr - g_libs[i].base, hex) - 1);  // без перевода строки
            (void)!write(fd, "\n", 1);
            break;
        }
    }
}

// карты памяти процесса, строки с подстрокой (например «libnaryadai»): зная базовый
// адрес либы, на десктопе по PC/LR восстановим исходную строку через addr2line.
// только read/write — безопасно из обработчика сигнала
void dump_map_lines(int fd, const char * needle) {
    int mf = open("/proc/self/maps", O_RDONLY);
    if (mf < 0) {  // сборка 19: карта вышла пустой — надо знать, почему: открываемся ли вообще
        static const char bad[] = "(maps открыть не удалось)\n";
        (void)!write(fd, bad, sizeof(bad) - 1);
        return;
    }
    // читаем кусками с переносом последней незавершённой строки: весь файл
    // у процесса с большой библиотекой больше 128 КБ — в сборках 15–18 из-за обрыва
    // на 128 КБ «карта памяти движка» выходила пустой (наши сегменты лежат
    // дальше этого предела), а базовый адрес liбы нужен, чтобы по PC/LR
    // восстановить на десктопе строку кода через addr2line
    static char maps[64 * 1024];  // статик — не давим стек обработчика
    int nl = 0; while (needle[nl]) ++nl;
    int hits = 0;
    long carry = 0;
    for (;;) {
        long got = carry;
        bool eof = false;
        while (got < (long) sizeof(maps)) {
            long r = read(mf, maps + got, sizeof(maps) - got);
            if (r <= 0) { eof = true; break; }
            got += r;
        }
        long end = got;
        if (!eof) { while (end > 0 && maps[end - 1] != '\n') --end; }
        long i = 0;
        while (i < end) {
            long j = i; while (j < end && maps[j] != '\n') ++j;
            long len = j - i;
            bool hit = false;
            for (long k = 0; !hit && k + nl <= len; ++k) {
                bool eq = true;
                for (int q = 0; q < nl; ++q) { if (maps[i + k + q] != needle[q]) { eq = false; break; } }
                hit = eq;
            }
            if (hit) { (void)!write(fd, maps + i, len); (void)!write(fd, "\n", 1); ++hits; }
            i = j + 1;
        }
        carry = got - end;
        if (carry) memmove(maps, maps + end, carry);
        if (eof) break;
    }
    if (!hits) {  // и это диагностика: файл прочитан, но нашей либы в нём нет
        static const char none[] = "(строк карты с таким именем нет)\n";
        (void)!write(fd, none, sizeof(none) - 1);
    }
    close(mf);
}

// замеры памяти прямо из /proc в журнал: MemAvailable (сколько ядру осталось
// дать этому процессу), VmRSS/VmHWM (сколько процесс уже трогает). только
// open/read/write и статические буферы — безопасно и при исчерпанной куче,
// и из обработчика сигнала
void journal_mem_fd(int fd, const char * label) {
    if (fd < 0) return;
    static char buf[8 * 1024];
    static const char * what[] = { "MemAvailable:", "MemTotal:", "VmRSS:", "VmHWM:" };
    static const char * file_of[] = { "/proc/meminfo", "/proc/meminfo", "/proc/self/status", "/proc/self/status" };
    (void)!write(fd, label, strlen(label));
    for (int w = 0; w < 4; ++w) {
        int f = open(file_of[w], O_RDONLY);
        if (f < 0) continue;
        long n = read(f, buf, sizeof(buf) - 1);
        close(f);
        if (n <= 0) continue;
        buf[n] = 0;
        const char * p = strstr(buf, what[w]);
        if (!p) continue;
        p += strlen(what[w]);
        while (*p == ' ' || *p == '\t') ++p;
        const char * q = p;
        while (*q >= '0' && *q <= '9') ++q;
        if (q == p) continue;
        static const char sp[] = " ";
        (void)!write(fd, sp, 1);
        (void)!write(fd, what[w], strlen(what[w]) - 1);  // без двоеточия
        (void)!write(fd, sp, 1);
        while (p < q) { (void)!write(fd, p, 1); ++p; }
        static const char kb[] = "kB;";
        (void)!write(fd, kb, 3);
    }
    (void)!write(fd, "\n", 1);
}

// страница отображена в памяти? mincore — только системный вызов: без памяти,
// без блокировок; им защищаем каждое чтение чужого стека в обработчике вылета
int page_mapped(unsigned long long a) {
    unsigned char vec = 0;
    return mincore(reinterpret_cast<void *>(static_cast<uintptr_t>(a & ~0xFFFULL)),
                   4096, &vec) == 0 && (vec & 1) != 0;
}

// значение — адрес внутри нашей движковой либы (весь llama/ggml/mtmd статически
// влинкованы в libnaryadai.so, значит все «свои» возвраты видны по этому диапазону)
int in_engine_lib(unsigned long long v) {
    for (int i = 0; i < g_nlibs; ++i) {
        if (strcmp(g_libs[i].name, "libnaryadai.so") == 0 &&
            v >= g_libs[i].base && v - g_libs[i].base < g_libs[i].size) return 1;
    }
    return 0;
}

void stop_label(char * lab, int * ln, int i) {  // «стопка N: » в буфер без printf
    const char * p = "стопка ";
    while (*p) lab[(*ln)++] = *p++;
    if (i >= 10) lab[(*ln)++] = char('0' + i / 10);
    lab[(*ln)++] = char('0' + i % 10);
    lab[(*ln)++] = ':'; lab[(*ln)++] = ' ';
}

// сборка 21: в bionic этого телефона нет unw_backtrace (журнал 20: «раскрутчика
// стека нет»), а сигнал 6 зовёт libc из своих проверок (Scudo/stack-smash/fortify) —
// без стека не назвать, КТО их позвал. Разворачиваем сами, двумя способами:
// 1) цепочка кадровых указателей x29: компилятор сохраняет пару (предыдущий x29,
//    адрес возврата) в [x29] и [x29+8]; если код с кадровыми указателями — это
//    точные стопки один за другим;
// 2) линеенный скан стека вверх от x29: все значения, попадающие в диапазон
//    нашей либы — кандидаты в адреса возврата; среди мусора есть настоящие,
//    на ПК по смещениям через addr2line разберём настоящие.
void journal_walk_fp(int fd, unsigned long long fp) {
    static const char head[] = "стопки по цепочке кадров (x29):\n";
    (void)!write(fd, head, sizeof(head) - 1);
    int printed = 0;
    for (int i = 0; i < 32 && fp; ++i) {
        if (!page_mapped(fp)) {
            static const char bad[] = "(цепочка ушла за пределы памяти)\n";
            (void)!write(fd, bad, sizeof(bad) - 1);
            break;
        }
        unsigned long long ret = *reinterpret_cast<unsigned long long *>(static_cast<uintptr_t>(fp + 8));
        unsigned long long next = *reinterpret_cast<unsigned long long *>(static_cast<uintptr_t>(fp));
        char lab[24]; int ln = 0; stop_label(lab, &ln, i);
        journal_addr_fd(fd, lab, ret);
        ++printed;
        // следующий кадр лежит выше текущего; прыжок странного размера = цепочка
        // оборвалась (в этих фреймах нет кадровых указателей) — останавливаемся
        if (next <= fp || next - fp > (1ULL << 20)) break;
        fp = next;
    }
    if (!printed) {
        static const char none[] = "(цепочка кадров не началась — x29 не используется)\n";
        (void)!write(fd, none, sizeof(none) - 1);
    }
}

void journal_stack_scan(int fd, unsigned long long from) {
    static const char head[] = "адреса движка в стеке (кандидаты в стопки):\n";
    (void)!write(fd, head, sizeof(head) - 1);
    int printed = 0;
    unsigned long long prev = 0;
    for (int i = 0; printed < 24 && i < 16384; ++i) {  // 128 КБ вверх от точки отсчёта
        unsigned long long a = (from & ~7ULL) + static_cast<unsigned long long>(i) * 8;
        if ((a & 0xFFF) == 0 && !page_mapped(a)) break;  // край стека — дальше не читаем
        unsigned long long v = *reinterpret_cast<unsigned long long *>(static_cast<uintptr_t>(a));
        if (v == prev || !in_engine_lib(v)) continue;
        char lab[24]; int ln = 0; stop_label(lab, &ln, printed);
        journal_addr_fd(fd, lab, v);
        prev = v; ++printed;
    }
    if (!printed) {
        static const char none[] = "(адресов движка в стеке не найдено)\n";
        (void)!write(fd, none, sizeof(none) - 1);
    }
}

// записанные при старте базовые адреса либ — по ним смещения из «стопок» превращаем
// на ПК в строки исходников (addr2line). Это надёжнее вычитки /proc/self/maps:
// журнал 19–20 показал, что карты могут выйти пустыми, а bases dl_iterate_phdr отдал
void journal_lib_bases(int fd) {
    static const char head[] = "движок в памяти:\n";
    (void)!write(fd, head, sizeof(head) - 1);
    for (int i = 0; i < g_nlibs; ++i) {
        (void)!write(fd, g_libs[i].name, strlen(g_libs[i].name));
        static const char sp[] = " база ";
        (void)!write(fd, sp, sizeof(sp) - 1);
        char hex[24];
        (void)!write(fd, hex, fmt_hex(g_libs[i].base, hex));
    }
    if (!g_nlibs) {
        static const char none[] = "(адреса либ не записаны)\n";
        (void)!write(fd, none, sizeof(none) - 1);
    }
}

// abort() в bionic шлёт SIGABRT ВСЕМ потокам процесса сразу, а не только тому,
// что его позвал: в журнале сборки 25 из-за этого печатались два дампа вылета
// одновременно и строки перемешивались в нечитаемую кашу. Разбирает вылет первый
// пришедший поток; остальные помечают «вылет был и у меня» и ждут, пока первый
// допишет разбор (после этого он же и умертвит процесс).
std::atomic<bool> g_crash_dumping{false};
std::atomic<bool> g_crash_dump_done{false};

void crash_handler(int sig, siginfo_t * info, void * uc_v) {
    // сборка 40: SIGSEGV раньше сюда не доходил (им заведует ART: на Java null-проверках
    // процесс встаёт именно этим сигналом и продолжает работу с NullPointerException).
    // Молчаливый вылет 39-й сборки при загрузке на GPU — либо SIGKILL (система убила за
    // память; неуловим, его объяснит метка уровня GPU в журнале), либо SIGSEGV внутри
    // драйвера Adreno. Теперь SIGSEGV тоже приходит сюда, но дамп пишем только явно
    // нативным вылетам: PC внутри нашей либы ИЛИ адрес сбоя далеко от нуля (Java
    // null-проверки встают у нуля). Остальные молча возвращаем прежнему обработчику —
    // Java-исключения и системные tombstone работают как прежде.
    if (sig == SIGSEGV) {
        auto * uc = static_cast<ucontext_t *>(uc_v);
        const unsigned long long pc = uc ? (unsigned long long) uc->uc_mcontext.pc : 0ull;
        const bool native_looking = in_engine_lib(pc) ||
                                    (uintptr_t) info->si_addr >= 0x10000ull;
        if (!native_looking) {
            if (g_segv_prev_installed) {
                sigaction(SIGSEGV, &g_prev_segv, nullptr);
            } else {
                struct sigaction dfl0;
                memset(&dfl0, 0, sizeof(dfl0));
                dfl0.sa_handler = SIG_DFL;
                sigaction(SIGSEGV, &dfl0, nullptr);
            }
            raise(SIGSEGV);
            return;
        }
    }
    if (g_crash_dumping.exchange(true)) {
        if (g_journal_path[0]) {
            int fd = open(g_journal_path, O_WRONLY | O_CREAT | O_APPEND, 0600);
            if (fd >= 0) {
                static const char dup[] = "\n(вылет и в этом потоке — разбор пишет первый)\n";
                (void)!write(fd, dup, sizeof(dup) - 1);
                close(fd);
            }
        }
        // к общему разбору не лезем; ждём (до 3 с), пока первый поток допишет
        // дамп и умертвит процесс. Если процесс почему-то жив — поток просто
        // продолжится с того места, где встал.
        for (int i = 0; i < 300 && !g_crash_dump_done.load(); ++i) {
            struct timespec ts;
            ts.tv_sec = 0; ts.tv_nsec = 10000000;  // 10 мс
            nanosleep(&ts, nullptr);
        }
        return;
    }
    if (g_journal_path[0]) {
        int fd = open(g_journal_path, O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (fd >= 0) {
            static const char pre[] = "\n─── НАТИВНЫЙ ВЫЛЕТ: сигнал ";
            (void)!write(fd, pre, sizeof(pre) - 1);
            int s = sig; char num[8]; int n = 0;
            do { num[n++] = char('0' + s % 10); s /= 10; } while (s);
            while (n) { char c = num[--n]; (void)!write(fd, &c, 1); }
            static const char mid[] = ", адрес сбоя ";
            (void)!write(fd, mid, sizeof(mid) - 1);
            char hex[24];
            int hn = fmt_hex((unsigned long long) (uintptr_t) info->si_addr, hex);
            (void)!write(fd, hex, hn);
            // при сигнале 6 (abort) «адрес сбоя» — мусор из si_value; настоящую точку
            // вылета дают PC (где процесс встал) и LR (кто вызвал abort — строка assert'а)
            if (uc_v) {
                auto * uc = static_cast<ucontext_t *>(uc_v);
                journal_addr_fd(fd, "точка остановки PC ", uc->uc_mcontext.pc);
                journal_addr_fd(fd, "кто вызвал стоп (LR) ", uc->uc_mcontext.regs[30]);
                // весь стек вылета: unw_backtrace асинхронно-небезопасна, но процесс уже
                // умирает, а .eh_frame-раскрутка в bionic блокировок не берёт — риск
                // умеренный, выгода (названное место вылета) решающая; на телефонах без
                // unw_backtrace вступают самописные разбор x29 и скан стека (сборка 21)
                static const char ste[] = "стопки в момент вылета:\n";
                (void)!write(fd, ste, sizeof(ste) - 1);
                if (g_unw_backtrace) {
                    static void * frames[24];
                    size_t nf = g_unw_backtrace(frames, 24);
                    for (size_t i = 0; i < nf; ++i) {
                        char lab[16]; int ln = 0;
                        stop_label(lab, &ln, (int) i);
                        (void)!write(fd, lab, ln);
                        journal_addr_fd(fd, "", (unsigned long long) frames[i]);
                    }
                } else {
                    static const char na[] = "(раскрутчика стека в этой Android нет)\n";
                    (void)!write(fd, na, sizeof(na) - 1);
                    // x29 при вылете указывает на реальный стек потока (сигнальный фрейм
                    // лежит на альтернативном стеке — на него смотреть бессмысленно)
                    unsigned long long fp = uc->uc_mcontext.regs[29];
                    journal_walk_fp(fd, fp);
                    journal_stack_scan(fd, fp ? fp : uc->uc_mcontext.sp);
                }
                // сколько памяти было у телефона и у процесса в момент вылета —
                // отличить «уперлись в RAM» от «сломалась логика движка»
                journal_mem_fd(fd, "память в момент вылета:");
                // базовый адрес нашей либы в памяти телефона — по нему вычтем смещение;
                // надёжный источник — записанные при старте базы (журналы 19–20 показали,
                // что вычитка карт может выходить пустой)
                journal_lib_bases(fd);
                static const char mape[] = "карта памяти движка:\n";
                (void)!write(fd, mape, sizeof(mape) - 1);
                dump_map_lines(fd, "libnaryadai");
            }
            static const char post[] = "(журнал выше — вплоть до точки вылета)\n";
            (void)!write(fd, post, sizeof(post) - 1);
            close(fd);
        }
    }
    g_crash_dump_done = true;  // ожидающие потоки из защиты выше могут отпускать
    // отдаём смерть обычному обработчику, чтобы ОС отработала вылет как обычно;
    // для SIGSEGV — прежнему (ART/debuggerd), чтобы tombstone остался как прежде
    struct sigaction back;
    memset(&back, 0, sizeof(back));
    back.sa_handler = SIG_DFL;
    if (sig == SIGSEGV && g_segv_prev_installed) back = g_prev_segv;
    sigaction(sig, &back, nullptr);
    raise(sig);
}

// кольцевой буфер для интерфейса; при исчерпанной памяти может и не состояться —
// поэтому вызывающим критичных мест он не нужен, главное — диск
void ring_add(const std::string & s) {
    std::lock_guard<std::mutex> lk(g_log_mtx);
    if (g_engine_log.size() >= 500) {
        g_engine_log.erase(g_engine_log.begin(), g_engine_log.begin() + 100);
    }
    g_engine_log.push_back(s);
}

// строка в журнал без единого выделения памяти — для мест, где память уже на исходе
void journal_raw(const char * p1, size_t n1, const char * p2 = nullptr, size_t n2 = 0) {
    if (g_journal_fd >= 0) {
        (void)!write(g_journal_fd, p1, n1);
        if (p2) (void)!write(g_journal_fd, p2, n2);
        (void)!write(g_journal_fd, "\n", 1);
    }
}

void note_log(const std::string & s) {
    try { ring_add(s); } catch (...) {}
    if (g_journal_fd >= 0) {  // и на диск — write() в открытый fd не требует памяти
        (void)!write(g_journal_fd, s.c_str(), s.size());
        (void)!write(g_journal_fd, "\n", 1);
    } else if (g_journal_path[0]) {  // запасной путь до открытия fd
        FILE * f = fopen(g_journal_path, "a");
        if (f) { fputs(s.c_str(), f); fputc('\n', f); fclose(f); }
    }
}

std::string engine_log_text() {
    std::lock_guard<std::mutex> lk(g_log_mtx);
    std::string out;
    for (const auto & s : g_engine_log) { out += s; out += '\n'; }
    return out;
}

// журнал пересыпается в Java через NewStringUTF; битые байты (не UTF-8) и
// управляющие символы в строке движка могут уронить процесс при копировании
// журнала — оставляем только корректные последовательности UTF-8, остальное «?»
void sanitize_utf8(std::string & s) {
    std::string out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = (unsigned char) s[i];
        if (c < 0x20 || c == 0x7F) { out += ' '; ++i; continue; }
        if (c < 0x80) { out += (char) c; ++i; continue; }
        size_t len = c >= 0xF0 ? 4 : (c >= 0xE0 ? 3 : (c >= 0xC0 ? 2 : 0));
        bool ok = len != 0 && i + len <= s.size();
        for (size_t j = 1; ok && j < len; ++j) {
            ok = ((unsigned char) s[i + j] & 0xC0) == 0x80;
        }
        if (ok) { out.append(s, i, len); i += len; } else { out += '?'; ++i; }
    }
    s.swap(out);
}

void log_to_logcat(ggml_log_level level, const char * text, void * /*user_data*/) {
    // DEBUG-сообщения llama.cpp (устройство графа на каждый микропакет — сотни строк)
    // забивают и кольцевой журнал на 500 строк, и logcat — полезное не прочитать;
    // в журнал и logcat пишем только INFO/WARN/ERROR и продолжения (CONT)
    if (level == GGML_LOG_LEVEL_DEBUG) return;
    int prio = ANDROID_LOG_INFO;
    if (level == GGML_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    // строки ggml могут не иметь \0 на конце куска — печатаем как есть, до \n
    std::string s(text);
    while (!s.empty() && (s.back() == '\n' || s.back() == '\r')) s.pop_back();
    sanitize_utf8(s);
    if (!s.empty()) {
        __android_log_write(prio, LOG_TAG, s.c_str());
        // дамп списка тензоров mtmd (сотни строк «tensor[NNN]») в журнал копирования
        // не кладём — он только шумит; в logcat он по-прежнему виден целиком
        if (s.find("tensor[") == std::string::npos) {
            note_log(s);
        }
    }
}

// единственная точка во всём ggml-CPU, откуда приходит статус ABORTED (=1):
// поток-пул опрашивает этот колбэк после каждого узла графа. При «failed to
// decode image» в журнале не видно, взведён ли флаг отмены на самом деле —
// помечаем первое срабатывание строкой в журнал (один раз за прогон: колбэк
// опрашивается на каждом узле, иначе журнал встанет горлом)
std::atomic<bool> g_abort_shown{false};

bool abort_cb(void * user_data) {
    auto * flag = static_cast<std::atomic<bool> *>(user_data);
    const bool on = flag->load(std::memory_order_relaxed);
    if (on && !g_abort_shown.exchange(true)) {
        note_log("движок: вычисление прервано флагом отмены");
    }
    return on;
}

bool progress_allow(float /*progress*/, void * user_data) {
    auto * flag = static_cast<std::atomic<bool> *>(user_data);
    return !flag->load(std::memory_order_relaxed);
}

long long now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

struct Engine {
    llama_model  * model = nullptr;
    llama_context * lctx = nullptr;
    mtmd_context * mctx  = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_batch_ext * dbatch = nullptr;      // батч из одного токена для генерации
    std::atomic<bool> cancel{false};
    std::atomic<bool> busy{false};
    std::string last_error;                  // причина отказа распознавания (для интерфейса)
    // ход распознавания для интерфейса: этап, сделано, всего
    std::atomic<int> prog_phase{0};          // 0 нет | 1 обработка снимка | 2 чтение+генерация
    std::atomic<int> prog_a{0};
    std::atomic<int> prog_b{0};
    // диагностика последнего прогона (мс и токены) — строкой под результатом,
    // чтобы без adb видеть, куда уходит время: фото/кодировщик/предзаполнение/генерация
    std::atomic<long long> st_total{0};
    std::atomic<long long> st_load{0};   // чтение снимка + сжатие + токенизация
    std::atomic<long long> st_enc{0};    // работа vision-кодировщика (по его графу)
    std::atomic<long long> st_pre{0};    // предзаполнение промпта в LLM
    std::atomic<long long> st_gen{0};    // генерация ответа
    std::atomic<long long> st_itok{0};   // визуальных токенов в промпте
    std::atomic<long long> st_ptok{0};   // всех токенов промпта
    std::atomic<long long> st_gtok{0};   // сгенерировано токенов
    std::atomic<long long> enc_t0_ms{-1}; // первое/последнее срабатывание колбэка графа кодировщика
    std::atomic<long long> enc_t1_ms{-1};
    // профиль vision-кодировщика: планировщик вызывает cb_eval на каждом узле его
    // графа, поэтому можно копить время по типам операций — так видно, что именно
    // «съедает» минуту на телефоне (главняя проблема скорости пока)
    long long prof_t0 = -1;               // момент запроса расчёта текущего узла
    int prof_nodes_total = 0;            // узлов кодировщика в этом прогоне
    int enc_nodes_last = 0;              // узлов графа в прошлом прогоне — знаменатель прогресса
    std::unordered_map<std::string, long long> prof_ms;
    std::unordered_map<std::string, int> prof_nodes;
};

// причина отказа загрузки движка — она вне Engine, т.к. движок не создан
std::string g_init_error;

// прогресс обработки снимка (vision): отмечает этап и слушает отмену
bool mtmd_prog(float progress, void * user_data) {
    auto * e = static_cast<Engine *>(user_data);
    if (e->cancel.load(std::memory_order_relaxed)) return false;
    e->prog_phase = 1;
    e->prog_a = static_cast<int>(progress * 100.0f);
    e->prog_b = 100;
    return true;
}

// затыкается в планировщик vision-кодировщика: вызывается на каждом узле его
// графа, поэтому отмена снимка ловится за доли секунды, а не после всего encode.
// ask=true — «нужен ли узел»: отказ растянул бы остаток графа в один расчёт,
// поэтому узел всегда «нужен», а срываемся на ask=false сразу после его расчёта.
bool mtmd_eval_cb(ggml_tensor * t, bool ask, void * user_data) {
    auto * e = static_cast<Engine *>(user_data);
    // заодно отмечаем границы работы кодировщика: первое срабатывание — старт
    // графа, каждое следующее — он ещё работает; последний узел закрывает окно
    const long long tnow = now_ms();
    if (e->enc_t0_ms.load(std::memory_order_relaxed) < 0) e->enc_t0_ms = tnow;
    e->enc_t1_ms = tnow;
    if (ask) {
        e->prof_t0 = tnow;
        return true;
    }
    // узел посчитан: заводим профиль по типам операций и настоящий прогресс
    // стадии «обработка снимка» (прошлый прогон подсказывает число узлов графа)
    if (e->prof_t0 >= 0) {
        const char * op = ggml_op_name(t->op);
        e->prof_ms[op] += tnow - e->prof_t0;
        e->prof_nodes[op]++;
        e->prof_t0 = -1;
    }
    e->prog_phase = 1;
    e->prog_a = ++e->prof_nodes_total;
    e->prog_b = e->enc_nodes_last;
    return !e->cancel.load(std::memory_order_relaxed);
}

// предварительное сжатие снимка под целевой лимит визуальных токенов.
// У LFM3-VL patch 16 и merge 2 (метаданные mmproj.gguf): на один визуальный
// токен уходит 16*2*16*2 = 1024 пикселя снимка, стороны выравниваются
// решателем до кратных 32. Бюджет с запасом 0.9 гарантирует, что после
// выравнивания число токенов не превысит целевое. Возвращает новый bitmap
// (владелец — вызывающий) или nullptr, если снимок уже укладывается в лимит.
// Лимит image_max_tokens в mtmd задаётся только при инициализации контекста,
// сеттера в API нет — поэтому per-call лимит делается сжатием снимка.
mtmd_bitmap * downscale_bitmap(const mtmd_bitmap * src, int max_tokens) {
    const uint32_t nx = mtmd_bitmap_get_nx(src);
    const uint32_t ny = mtmd_bitmap_get_ny(src);
    const double budget = (double) max_tokens * (16.0 * 2.0 * 16.0 * 2.0) * 0.9;
    if ((double) nx * (double) ny <= budget) return nullptr;
    const double scale = std::sqrt(budget / ((double) nx * (double) ny));
    uint32_t w = (uint32_t) (std::floor(nx * scale / 32.0) * 32.0);
    uint32_t h = (uint32_t) (std::floor(ny * scale / 32.0) * 32.0);
    if (w < 32) w = 32;
    if (h < 32) h = 32;
    if (w >= nx && h >= ny) return nullptr;

    const unsigned char * s = mtmd_bitmap_get_data(src);
    std::vector<unsigned char> dst((size_t) w * h * 3);
    // box-фильтр: пиксел приёмника — среднее своего прямоугольника источника;
    // при уменьшении в разы цифры остаются читаемыми, в отличие от выборки
    for (uint32_t y = 0; y < h; y++) {
        const double fy0 = (double) y * ny / h;
        const double fy1 = (double) (y + 1) * ny / h;
        const uint32_t iy0 = (uint32_t) fy0;
        const uint32_t iy1 = (uint32_t) std::max(std::ceil(fy1), fy0 + 1.0);
        for (uint32_t x = 0; x < w; x++) {
            const double fx0 = (double) x * nx / w;
            const double fx1 = (double) (x + 1) * nx / w;
            const uint32_t ix0 = (uint32_t) fx0;
            const uint32_t ix1 = (uint32_t) std::max(std::ceil(fx1), fx0 + 1.0);
            double r = 0, g = 0, b = 0;
            size_t n = 0;
            for (uint32_t sy = iy0; sy < iy1 && sy < ny; sy++) {
                const unsigned char * row = s + (size_t) sy * nx * 3;
                for (uint32_t sx = ix0; sx < ix1 && sx < nx; sx++) {
                    r += row[sx * 3 + 0];
                    g += row[sx * 3 + 1];
                    b += row[sx * 3 + 2];
                    n++;
                }
            }
            if (n == 0) n = 1;
            unsigned char * d = &dst[((size_t) y * w + x) * 3];
            d[0] = (unsigned char) (r / n + 0.5);
            d[1] = (unsigned char) (g / n + 0.5);
            d[2] = (unsigned char) (b / n + 0.5);
        }
    }
        return mtmd_bitmap_init(w, h, dst.data());
}

// нарезка горизонтальной полосы [y0, y0+h) без изменения масштаба — режим
// «полоски» (сборка 35). Каждая полоса потом уходит в модель отдельной
// картинкой того же запроса: attention vision-кодировщика считается
// квадратично ВНУТРИ каждой картинки, поэтому несколько полос одной площади
// заметно дешевле одного целого кадра, а разрешение на строку текста выше.
mtmd_bitmap * crop_strip(const mtmd_bitmap * src, uint32_t y0, uint32_t h) {
    const uint32_t nx = mtmd_bitmap_get_nx(src);
    const unsigned char * s = mtmd_bitmap_get_data(src);
    std::vector<unsigned char> dst((size_t) nx * h * 3);
    std::memcpy(dst.data(), s + (size_t) y0 * nx * 3, (size_t) nx * h * 3);
    return mtmd_bitmap_init(nx, h, dst.data());
}

std::string jstring_to_utf8(JNIEnv * env, jstring s) {
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// === приковка расчётных нитей к большим ядрам ==================================
// Android сам раскидывает нити по ядрам, и нити движка попадают на экономичные
// ядра (A510 в 8+ Gen 1), которые в разы медленнее больших. Приковуем текущую
// нить к большим ядрам: нити, созданные ggml, наследуют маскировку от создавшей
// их нити. sched_setaffinity появляется в bionic только с API 28, а у нас
// minSdk 26 — берём функцию через dlsym; если её нет или ядро отказало —
// просто ничего не меняем.
bool pin_to_big_cores(int want) {
    auto set_aff = reinterpret_cast<int (*)(int, size_t, const cpu_set_t *)>(
        dlsym(RTLD_DEFAULT, "sched_setaffinity"));
    if (!set_aff) return false;

    // «ёмкость» ядра (условные DMIPS, 0..1024) ядро ядра различает надёжнее,
    // чем максимальная частота: на некоторых Xiaomi частоты во всех ядрах
    // одинаковые, и по частотам можно ошибиться ядром вниз. Частоту используем
    // как запасной вариант, если ёмкости в системе нет.
    long val[32] = {0};
    int ncpu = 0;
    for (int i = 0; i < 32; i++) {
        char path[128];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        FILE * f = fopen(path, "r");
        if (!f) {
            snprintf(path, sizeof(path),
                     "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_max_freq", i);
            f = fopen(path, "r");
            if (!f) break;
        }
        long v = 0;
        if (fscanf(f, "%ld", &v) != 1) v = 0;
        fclose(f);
        val[ncpu++] = v;
    }
    if (ncpu == 0) return false;

    // порядок ядер от самых быстрых к медленным (сортировка выбором — ядер мало)
    int order[32];
    for (int i = 0; i < ncpu; i++) order[i] = i;
    for (int a = 0; a < ncpu; a++)
        for (int b = a + 1; b < ncpu; b++)
            if (val[order[b]] > val[order[a]]) {
                int t = order[a]; order[a] = order[b]; order[b] = t;
            }
    if (val[order[0]] == val[order[ncpu - 1]]) return false; // ядра одинаковые — приковка бессмысленна

    // берём ровно столько самых ёмких ядер, сколько нитей у движка:
    // в 8+ Gen 1 это X2 и три A710
    cpu_set_t set;
    CPU_ZERO(&set);
    int chosen = want < ncpu ? want : ncpu;
    for (int k = 0; k < chosen; k++) CPU_SET(order[k], &set);
    if (set_aff(0, sizeof(set), &set) != 0) {
        LOGE("приковка нитей: ядро отказало (errno %d)", errno);
        return false;
    }
    LOGI("приковали расчётные нити к %d ядрам (ёмкость %ld)", chosen, val[order[chosen - 1]]);
    return true;
}

// ─── сборка 40: уровни GPU и метка уровня ───
// Вылет 39-й сборки: журнал оборвался на первой выгрузке весов в Vulkan (после строк
// инициализации CPU-бэкенда, до сводки размеров буферов), блока «НАТИВНЫЙ ВЫЛЕТ» нет —
// процесс убила система (SIGKILL за память, неуловим). Сборка 40 подтвердила причину
// (журнал 21.11 02:51): Adreno — IGPU, старый поиск его не находил, лестница не
// запускалась, но уже регистрация Vulkan-бэкенда отключала mmap-загрузку весов
// (у встроенных GPU mmap_support=false) → 993 МиБ весов читались в обычную память
// поверх репака KleidiAI → конец памяти → убийство. Сборка 41: IGPU находится,
// mmap включён явно, CPU-уровни ограничены CPU-устройством. Чтобы приложение не
// вылетало по кругу, перед каждой
// GPU-попыткой пишем метку «attempt N» в файл gpu_state (папка модели), после полной
// готовности движка — «start N». Процесс умерли посреди попытки — следующий запуск видит
// «attempt N» и начинает с уровня N-1. Сборка 42: распознавание тоже перевооружает
// «attempt N» и закрепляет «start N» только дожив до ответа — так вылет на любом
// GPU-этапе понижает уровень, а успешная работа её подтверждает. Уровни:
//   3 — все слои модели + кодировщик снимка на GPU (как в 39-й сборке);
//   2 — кодировщик снимка на GPU, слои модели на CPU (меньше GPU-памяти, а кодировщик —
//       самая долгая часть прежнего CPU-пути: ~164 с против нескольких секунд на GPU);
//   1 — прежний проверенный CPU-путь (сборок 33–38).
// Метка уровень только понижает; чтобы движок снова попробовал GPU — удалить файл
// gpu_state (об этом говорит строка журнала).
int read_gpu_tier(bool & crashed_last) {
    crashed_last = false;
    if (!g_journal_path[0]) return 3;
    const char * slash = strrchr(g_journal_path, '/');
    if (!slash) return 3;
    char path[512];
    snprintf(path, sizeof(path), "%.*s/gpu_state", (int) (slash - g_journal_path), g_journal_path);
    FILE * f = fopen(path, "r");
    if (!f) return 3;  // метки нет — свежая установка, пробуем максимальный уровень
    char buf[64] = {0};
    const bool got = fgets(buf, sizeof(buf), f);
    fclose(f);
    if (!got) return 3;
    int tier = 0;
    if (strncmp(buf, "attempt ", 8) == 0) { tier = atoi(buf + 8); crashed_last = tier >= 1; }
    else if (strncmp(buf, "start ", 6) == 0) tier = atoi(buf + 6);
    if (tier < 1 || tier > 3) return 3;
    return tier;
}

void write_gpu_state(const char * state, int tier) {
    if (!g_journal_path[0]) return;
    const char * slash = strrchr(g_journal_path, '/');
    if (!slash) return;
    char path[512];
    snprintf(path, sizeof(path), "%.*s/gpu_state", (int) (slash - g_journal_path), g_journal_path);
    FILE * f = fopen(path, "w");
    if (!f) return;
    fprintf(f, "%s %d\n", state, tier);
    fclose(f);
}

// MemAvailable в КиБ (0 и меньше — не удалось прочитать)
long mem_available_kb() {
    int fd = open("/proc/meminfo", O_RDONLY);
    if (fd < 0) return -1;
    static char buf[4096];
    const long n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = 0;
    const char * p = strstr(buf, "MemAvailable:");
    if (!p) return -1;
    p += strlen("MemAvailable:");
    while (*p == ' ' || *p == '\t') ++p;
    return atol(p);
}

long file_mb(const char * path) {
    struct stat st;
    if (stat(path, &st) != 0) return -1;
    return (long) (st.st_size / (1024 * 1024));
}

// сборка 42: уровень GPU, реально выбранный при инициализации (2 или 3; 0 — GPU
// не участвует). Метка уровня живёт по-новому: «attempt N» пишется перед GPU-
// загрузкой И перед каждым распознаванием, а «start N» — только когда движок
// полностью готов и когда распознавание дожило до ответа. Так вылет на любом
// GPU-этапе (загрузка весов, кодировщик, расчёт) понижает уровень на следующем
// запуске, а успешная работа уровень закрепляет; прежнее закрепление сразу после
// контекста допускало круговые вылеты, если убийство приходило позже
int g_gpu_tier_active = 0;

int g_want_threads = 4; // задаётся в nativeInit, повторяет в nativeRecognize

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeInit(
        JNIEnv * env, jobject /*thiz*/, jstring modelPath, jstring mmprojPath, jint nThreads) {

    // приковуемся до создания пулов нитей ggml — они унаследуют маскировку
    g_want_threads = (int) nThreads;
    pin_to_big_cores(g_want_threads);

    ggml_backend_load_all();
    // НАРЯДФОТО (сборка 39): последняя попытка — Vulkan GPU (согласие пользователя
    // получено; CPU-путь упёрся в потолок, сборки 33–38). Перечисляем устройства,
    // которые движок зарегистрировал: журнал обязан показать, что есть в телефоне
    // и что выбрано. Если GPU открылся — пробуем все слои модели и кодировщик
    // снимка на нём; любая неудача инициализации — откат на прежний CPU-путь.
    ggml_backend_dev_t gpu_dev = nullptr;
    ggml_backend_dev_t cpu_dev = nullptr;
    {
        std::string devs;
        for (size_t i = 0, n = ggml_backend_dev_count(); i < n; i++) {
            ggml_backend_dev_t d = ggml_backend_dev_get(i);
            if (!devs.empty()) devs += ", ";
            devs += ggml_backend_dev_name(d);
            // сборка 41: Adreno — встроенный GPU, и ggml-vulkan помечает его типом
            // IGPU, а не GPU (ggml_backend_vk_device_get_type: is_integrated_gpu).
            // В сборках 39–40 поиск смотрел только на GPU-тип — устройство не
            // находилось, лестница уровней не запускалась, и при этом одна только
            // регистрация Vulkan-бэкенда сдвигала загрузку весов с mmap на чтение
            // в обычную память (у встроенных GPU mmap_support=false) — отсюда оба
            // вылета при загрузке. Теперь IGPU считается GPU, CPU-устройство тоже
            // запоминается (им ограничиваем модель на CPU-уровнях лестницы).
            const enum ggml_backend_dev_type dt = ggml_backend_dev_type(d);
            if ((dt == GGML_BACKEND_DEVICE_TYPE_GPU || dt == GGML_BACKEND_DEVICE_TYPE_IGPU) && !gpu_dev) gpu_dev = d;
            if (dt == GGML_BACKEND_DEVICE_TYPE_CPU && !cpu_dev) cpu_dev = d;
        }
        note_log("движок: устройства движка: " + (devs.empty() ? std::string("нет") : devs));
    }
    if (gpu_dev) {
        // сборка 40: инициализация Vulkan загрузила драйверные либы (libvulkan, Adreno) —
        // дописываем их базовые адреса (вылет в драйвере должен расшифровываться именем
        // либы) и замеряем память сразу после инициализации драйвера
        record_lib_bases();
        journal_mem_fd(g_journal_fd, "движок: память после инициализации Vulkan:");
    }
    mtmd_helper_log_set(log_to_logcat, nullptr);
    // kleidiai печатает выбор ускоряющих ядер через собственный ggml-логгер —
    // без него эти строки не попадут ни в logcat, ни в журнал для копирования
    ggml_log_set(log_to_logcat, nullptr);
    // сообщения самой llama.cpp (почему не удалось вписать пачку токенов в память и т.п.)
    // идут через отдельный логгер движка — без него они пропадали в stderr и журнал
    // оставался слепым при отказе распознавания
    llama_log_set(log_to_logcat, nullptr);
    note_log("движок: загрузка модели в память — старт");
    journal_mem_fd(g_journal_fd, "движок: память перед загрузкой весов:");
    // НАРЯДФОТО (сборка 31): секундомер по фазам инициализации. Журнал знал порядок
    // меток, но не длительности, а жалоба «загрузка в память медленная» требует чисел:
    // сколько едят веса (чтение гигабайта + KleidiAI-репак ~345 весей в один поток),
    // контекст, mmproj. Хвост фаз приписан к прежним меткам — парсинг не ломается.
    const long long t_init = now_ms();
    long long t_phase = t_init;

    const std::string model = jstring_to_utf8(env, modelPath);
    const std::string mmproj = jstring_to_utf8(env, mmprojPath);
    g_init_error.clear();

    auto * e = new Engine();
    e->cancel = false;

    llama_model_params mparams = llama_model_default_params();
    mparams.progress_callback = progress_allow;
    mparams.progress_callback_user_data = &e->cancel;

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 4096;
    cparams.n_batch = 2048;
    // микропакет равен визуальному лимиту токенов: полоса фото (до 512 токенов) должна
    // целиком влезать в один микропакет — гибридная память модели (свёртка+внимание)
    // не умеет делить пакет пополам и при 128 отказывалась вписывать 175 токенов фото
    cparams.n_ubatch = 512;
    cparams.n_seq_max = 1;
    cparams.n_threads = nThreads;
    cparams.n_threads_batch = nThreads;
    // НАРЯДФОТО (сборка 33): Flash Attention языковой модели снова по умолчанию (AUTO →
    // ENABLED). Эксперимент сборки 32 (DISABLED ради обхода slow split_kv-декода,
    // ops.cpp:9441) ПРОВАЛЕН журналом 19.11 23:30: «подробно» генерация лишь 1.15→1.49 ток/с
    // (split_kv не был виновником), предзаполнение языковой модели 12→61 с при кратко и
    // 46→329 с при подробно, кодировщик 43→61 / 153→229 с; attention обычным путём
    // MUL_MAT+Softmax на наших весах медленнее FA — оставляем FA.
    cparams.abort_callback = abort_cb;
    cparams.abort_callback_data = &e->cancel;

    // НАРЯДФОТО (сборка 40): лестница уровней GPU вместо одной попытки (см. комментарий
    // у read_gpu_tier). 39-я сборка на этом телефоне оборвалась при выгрузке весов в
    // Vulkan; перед GPU-попыткой ставится метка в файл gpu_state, и если запуск после
    // неё сорвался — следующий запуск сам понижает уровень: 3 = все слои + кодировщик
    // на GPU → 2 = только кодировщик на GPU (самая медленная часть на CPU) → 1 = CPU.
    // Ворота памяти: у Adreno видеопамять — обычная системная ОЗУ (UMA), а вылет 39-й
    // похож на убийство за память; при явном дефиците GPU-попытку не начинаем вовсе.
    const long lm_mb = file_mb(model.c_str());
    const long mm_mb = file_mb(mmproj.c_str());
    {
        char buf[160];
        snprintf(buf, sizeof(buf), "движок: размеры весов: модель %ld MiB, mmproj %ld MiB",
                 lm_mb, mm_mb);
        note_log(buf);
    }
    bool crashed_last = false;
    int start_tier = read_gpu_tier(crashed_last);
    if (gpu_dev == nullptr) {
        start_tier = 1;  // Vulkan-устройства в телефоне нет — лестница не нужна
    } else if (crashed_last) {
        const int lower = start_tier > 1 ? start_tier - 1 : 1;
        char buf[288];
        snprintf(buf, sizeof(buf),
                 "движок: прошлый запуск оборвался на GPU-уровне %d — понижаю до уровня %d "
                 "(метка уровня: файл gpu_state в папке модели, удали его, чтобы снова попробовать GPU)",
                 start_tier, lower);
        note_log(buf);
        start_tier = lower;
    }
    bool mtmd_gpu = false;
    for (int tier = start_tier; tier >= 1; tier--) {
        const bool lm_gpu = (tier == 3);   // слои языковой модели на GPU
        const bool mm_gpu = (tier >= 2);   // кодировщик снимка (mtmd) на GPU
        if (mm_gpu) {
            const long RESERVE_MB = 800;  // стейджинг выгрузки весов + оверхед драйвера + процесс
            const long need = mm_mb + (lm_gpu ? lm_mb : 0) + RESERVE_MB;
            const long avail = mem_available_kb() / 1024;
            if (avail >= 0 && need > avail) {
                char buf[224];
                snprintf(buf, sizeof(buf),
                         "движок: GPU-уровень %d требует ~%ld MiB свободной памяти, сейчас ~%ld MiB — пропускаю попытку",
                         tier, need, avail);
                note_log(buf);
                continue;
            }
            write_gpu_state("attempt", tier);  // метка ДО попытки: вылет не успеет её стереть
        }
        mparams.n_gpu_layers = lm_gpu ? -1 : 0;
        // сборка 41: режим загрузки задаём явно (LLAMA_LOAD_MODE_MMAP) — при AUTO
        // llama.cpp сам отключает mmap, если среди устройств модели оказался
        // встроенный GPU (mmap_support=false): именно так сборки 39–40 грузили
        // 993 МиБ весов в обычную память и получали OOM-убийство при load_tensors.
        // На CPU-уровнях лестницы (1–2) к модели приписываем только CPU-устройство:
        // путь загрузки становится ровно тем, что работал в сборках 33–38 (mmap +
        // KleidiAI-репак), а Vulkan0 остаётся незанятым. На уровне 3 устройства
        // выбирает сам llama (Vulkan0), mmap при этом читает файл отображёнными
        // страницами, а в память ложатся только GPU-буферы весов.
        ggml_backend_dev_t dev_list[2] = { cpu_dev, nullptr };
        mparams.devices = (!lm_gpu && cpu_dev) ? dev_list : nullptr;
        mparams.load_mode = LLAMA_LOAD_MODE_MMAP;

        e->model = llama_model_load_from_file(model.c_str(), mparams);
        if (!e->model) {
            if (tier > 1) {
                char buf[128];
                snprintf(buf, sizeof(buf), "движок: веса не легли на уровне %d — понижаю уровень", tier);
                note_log(buf);
                continue;
            }
            LOGE("model load failed: %s", model.c_str());
            g_init_error = "файл модели не открылся или повреждён — качни модель заново";
            delete e;
            return 0;
        }
        // фазовые метки: при тихом вылете хвост журнала точно скажет, на каком шаге встал процесс
        {
            const long long t = now_ms();
            char buf[192];
            snprintf(buf, sizeof(buf),
                     "движок: веса модели в памяти — строим контекст llama (веса+репак %lld мс)",
                     t - t_phase);
            t_phase = t;
            note_log(buf);
        }
        journal_mem_fd(g_journal_fd, "движок: память после весов, до контекста:");

        e->lctx = llama_init_from_model(e->model, cparams);
        if (!e->lctx) {
            llama_model_free(e->model);
            e->model = nullptr;
            if (tier > 1) {
                char buf[128];
                snprintf(buf, sizeof(buf), "движок: контекст не построился на уровне %d — понижаю уровень", tier);
                note_log(buf);
                continue;
            }
            LOGE("llama context init failed");
            g_init_error = "не хватило ОЗУ для контекста модели — закрой другие приложения";
            delete e;
            return 0;
        }
        mtmd_gpu = mm_gpu;
        if (tier == 3) {
            note_log(("движок: режим — все слои и кодировщик снимка на GPU: " +
                      std::string(ggml_backend_dev_name(gpu_dev))).c_str());
        } else if (tier == 2) {
            note_log(("движок: режим — кодировщик снимка на GPU (" +
                      std::string(ggml_backend_dev_name(gpu_dev)) + "), слои модели на CPU").c_str());
        } else if (start_tier > 1) {
            note_log("движок: режим — CPU (после неудач на GPU)");
        } else {
            note_log("движок: режим — CPU (GPU не найден)");
        }
        // сборка 42: уровень не закрепляется сразу — закрепление происходит после
        // полной готовности движка и после первого успешного распознавания
        // (g_gpu_tier_active); до тех пор метка остаётся «attempt N» и любой
        // срыв понижает уровень
        g_gpu_tier_active = (tier >= 2) ? tier : 0;
        break;
    }
    char cpnote[160];
    snprintf(cpnote, sizeof(cpnote),
             "движок: контекст n_ctx=%d n_batch=%d n_ubatch=%d нитей=%d",
             (int) cparams.n_ctx, (int) cparams.n_batch, (int) cparams.n_ubatch, (int) nThreads);
    note_log(cpnote);
    e->vocab = llama_model_get_vocab(e->model);

    mtmd_context_params mtp = mtmd_context_params_default();
    // НАРЯДФОТО (сборка 39): кодировщик снимка следует за моделью: если веса
    // легли на GPU — mtmd сам выбирает GPU-устройство (mtmd_select_device);
    // на CPU — как прежде (патч mtmd-kleidiai-buft срабатывает только на CPU-
    // буфере, на GPU-пути он бездействует, weights идут в Vulkan-буферы).
    // Сборка 40: уровень 2 лестницы — кодировщик на GPU при слоях модели на CPU,
    // поэтому решение берётся из выбранного уровня (mtmd_gpu), а не из n_gpu_layers.
    mtp.use_gpu = mtmd_gpu;
    // НАРЯДФОТО (сборка 33): vision-кодировщик снова с Flash Attention по умолчанию (AUTO →
    // ENABLED). Эксперимент сборки 32 (DISABLED) ПРОВАЛЕН: обычный путь MUL_MAT→Softmax→MUL_MAT
    // оказался МЕДЛЕННЕЕ FA — кодировщик 43→61 с при 432 токенах и 153→229 с при 910
    // (журнал 19.11 23:30). FA по-прежнему медленный: по журналу 20.11 это tiled-NEON
    // путь на 1728 патчах (FA-DBG N=1728, neon=1 tiled=1) ≈ 5 GFLOPS — лишь ~20% пика
    // NEON (прежняя оценка 0.09 GFLOPS была моя ошибка в N: патчей не 432, а 1728);
    // копать микрокерна,
    // патч mtmd-vision-fa-keep-f32-kv снова в деле.
    mtp.print_timings = false;
    mtp.n_threads = nThreads;
    mtp.progress_callback = mtmd_prog;
    mtp.progress_callback_user_data = e;
    mtp.cb_eval = mtmd_eval_cb;
    mtp.cb_eval_user_data = e;
    // абсолютный потолок визуальных токенов: метаданные mmproj разрешают
    // гигантский снимок (~3000 визуальных токенов) — attention кодировщика
    // квадратична, и обработка фото глотает минуту на телефоне. Типовые цели
    // ниже (512 по типу фото) передаются в nativeRecognize, там снимок
    // поджимается до нужного числа пикселей.
    mtp.image_max_tokens = 1024;

    {
        const long long t = now_ms();
        char buf[192];
        snprintf(buf, sizeof(buf),
                 "движок: контекст llama готов (%lld мс) — старт загрузки mmproj",
                 t - t_phase);
        t_phase = t;
        note_log(buf);
    }
    e->mctx = mtmd_init_from_file(mmproj.c_str(), e->model, mtp);
    if (!e->mctx) {
        LOGE("mtmd init failed: %s", mmproj.c_str());
        g_init_error = "файл mmproj повреждён или не подходит к этой модели";
        llama_free(e->lctx);
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    e->dbatch = llama_batch_ext_init(e->lctx);

    {
        const long long t = now_ms();
        char buf[256];
        snprintf(buf, sizeof(buf),
                 "движок: mmproj загружен (%lld мс) — движок полностью готов, вся загрузка %lld мс",
                 t - t_phase, t - t_init);
        note_log(buf);
    }
    // сборка 42: движок полностью готов (веса, контекст и кодировщик — всё, что
    // требовало GPU, уже загружено) — здесь закрепляем уровень впервые
    if (g_gpu_tier_active) write_gpu_state("start", g_gpu_tier_active);
    LOGI("engine ready: n_ctx=%u n_threads=%d", cparams.n_ctx, (int) nThreads);
    return reinterpret_cast<jlong>(e);
}

// Возвращает UTF-8 байты ответа; nullptr (null из Kotlin) — ошибка или отмена.
JNIEXPORT jbyteArray JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeRecognize(
        JNIEnv * env, jobject /*thiz*/, jlong handle, jstring imagePath, jstring prompt,
        jint nPredict, jint imageMaxTokens, jint nStrips) {

    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e || !e->lctx || !e->mctx) return nullptr;

    // защита от повторного одновременного вызова
    bool expected = false;
    if (!e->busy.compare_exchange_strong(expected, true)) {
        e->last_error = "предыдущее распознавание ещё не остановилось — подожди пару секунд";
        return nullptr;
    }
    // busy снимается только при полном выходе из функции: выгрузка ждёт именно его
    struct BusyGuard {
        Engine * e;
        ~BusyGuard() { e->busy = false; }
    } guard{e};
    e->cancel = false;
    g_abort_shown = false;
    e->last_error.clear();
    e->prog_phase = 0;
    e->prog_a = 0;
    e->prog_b = 0;
    for (auto * p : { &e->st_total, &e->st_load, &e->st_enc, &e->st_pre,
                      &e->st_gen, &e->st_itok, &e->st_ptok, &e->st_gtok }) p->store(0);
    e->enc_t0_ms = -1;
    e->enc_t1_ms = -1;
    e->prof_t0 = -1;
    e->prof_nodes_total = 0;
    e->prof_ms.clear();
    e->prof_nodes.clear();
    // «полоски» (сборка 35): число горизонтальных полос, в которые режется лист;
    // 1 — прежний одиночный снимок. Строка старта различает режимы в журнале.
    int nStripsC = nStrips;
    if (nStripsC < 1) nStripsC = 1;
    if (nStripsC > 6) nStripsC = 6;
    const long long t_all0 = now_ms();
    char sstart[160];  // сборка 41: буфер был 80 — строка на UTF-8 обрезалась
                       // ровно на «, полосок=N» (предупреждение компилятора
                       // -Wformat-truncation; в журнале маркера полосок не было)
    snprintf(sstart, sizeof sstart, "распознавание: старт (приковка ядер выполнена, полосок=%d)", nStripsC);
    note_log(sstart);
    // сборка 42: перевооружение метки перед каждой попыткой распознавания — вылет
    // в GPU-расчёте понизит уровень на следующем запуске (после успешного ответа
    // метка закрепится обратно)
    if (g_gpu_tier_active) write_gpu_state("attempt", g_gpu_tier_active);

    // эта нить тоже участвует в расчётах (главная в пуле ggml) — приковуем и её:
    // корутина Kotlin могла попасть на другой поток пула с обычной маскировкой
    pin_to_big_cores(g_want_threads);

    std::string out;
    bool failed = false;

    const std::string imgPath = jstring_to_utf8(env, imagePath);
    const std::string promptStr = jstring_to_utf8(env, prompt);
    // целевой лимит визуальных токенов (Kotlin подбирает по типу фото);
    // рамки те же, что у абсолютного потолка mtp.image_max_tokens ниже
    int imgTok = imageMaxTokens;
    if (imgTok < 64 || imgTok > 1024) imgTok = 1024;

    do { // единый выход по ошибке
        // 1) картинка
        mtmd_helper_init_opt init_opt = mtmd_helper_init_opt_default();
        auto media = mtmd_helper_bitmap_init_from_file(e->mctx, imgPath.c_str(), false, init_opt);
        if (!media.bitmap) {
            LOGE("bitmap load failed: %s", imgPath.c_str());
            e->last_error = "не удалось прочитать файл фото";
            failed = true;
            break;
        }
        // прижимаем снимок к лимиту этого типа фото: кодировщик — почти всё
        // время этапа «Обрабатываем снимок», и его работа растёт с числом токенов.
        // «Полоски» (сборка 35): лист на N горизонтальных полос с перекрытием
        // ~1/8 полосы, каждая прижимается к imgTok и идёт в модель отдельной
        // картинкой одного запроса (жалоба 19–20.11: «номер» не читается даже
        // подробно — целому кадру не хватает разрешения, а kv-квадратика внутри
        // полос в разы меньше, чем у одного большого кадра той же площади).
        std::vector<mtmd_bitmap *> owned;   // всё созданное здесь, освобождаем ниже
        std::vector<const mtmd_bitmap *> used;
        const uint32_t ny_all = mtmd_bitmap_get_ny(media.bitmap);
        if (nStripsC > 1 && ny_all >= 256) {
            const uint32_t base = ny_all / nStripsC;
            const uint32_t ov = base / 8;              // перекрытие соседних полос
            const uint32_t sh = base + ov;             // высота полосы
            const uint32_t last = ny_all - sh;         // старт последней: низ впритык
            char snote[96];
            snprintf(snote, sizeof snote, "распознавание: полосок=%d, полоса %u px из %u (перекрытие %u)",
                     nStripsC, sh, ny_all, ov);
            note_log(snote);
            for (int i = 0; i < nStripsC; i++) {
                const uint32_t y0 = (last * (uint32_t) i) / (uint32_t) (nStripsC - 1);
                mtmd_bitmap * strip = crop_strip(media.bitmap, y0, sh);
                owned.push_back(strip);
                mtmd_bitmap * scaled = downscale_bitmap(strip, imgTok);
                if (scaled) owned.push_back(scaled);
                used.push_back(scaled ? scaled : strip);
            }
        } else {
            if (nStripsC > 1) note_log("распознавание: снимок слишком низкий для полос — один кадр");
            mtmd_bitmap * scaled = downscale_bitmap(media.bitmap, imgTok);
            if (scaled) owned.push_back(scaled);
            used.push_back(scaled ? scaled : media.bitmap);
        }
        const size_t n_img_chunks = used.size(); // для прикидки прогресса кодировщика

        // 2) промпт собираем вручную — ровно по формату thinking-off, проверенному
        // на ПК (tmp_llamaprobe/full_prompt_thinkoff.txt). Чат-шаблон GGUF включает
        // «размышление» (<think>…) по умолчанию, а llama_chat_apply_template не
        // умеет передать enable_thinking=false: весь бюджет генерации уходил во
        // внутренний черновик, до ответа дело не доходило. Модель зафиксирована
        // (пара GGUF сверяется по точному размеру), поэтому формат постоянен.
        // BOS здесь — литеральный <|startoftext|>: в GGUF add_bos_token=false,
        // так что add_special токенизатора ничего лишнего не добавит.
        std::string pre  = std::string("<|startoftext|><|im_start|>user\n") + mtmd_default_marker() + "\n";
        std::string post = promptStr + "<|im_end|>\n<|im_start|>assistant\n<think></think>";

        // одна картинка — прежняя проверенная форма (маркер в тексте);
        // несколько — каноническая из mtmd-cli (eval_message): текст между
        // картинками без маркеров, медиа-маркер вставляет сам add_media перед
        // каждой bitmap-частью
        if (n_img_chunks > 1) pre = std::string("<|startoftext|><|im_start|>user\n");
        std::string nl = "\n";

        mtmd_input_text t0{ pre.data(), pre.size(), false, true };
        mtmd_input_text tnl{ nl.data(), nl.size(), false, true };
        mtmd_input_text t1{ post.data(), post.size(), false, true };
        std::vector<mtmd_input_part> parts;
        for (size_t i = 0; i < n_img_chunks; i++) {
            parts.push_back({ i == 0 ? &t0 : &tnl, nullptr });
            parts.push_back({ nullptr, used[i] });
        }
        parts.push_back({ &t1, nullptr });
        std::vector<const mtmd_input_part *> parts_ptr;
        for (auto & p : parts) parts_ptr.push_back(&p);

        // 3) новая последовательность: чистим KV, токенизируем, прогоняем промпт
        llama_memory_clear(llama_get_memory(e->lctx), true);

        mtmd_input_chunks * chunks = mtmd_input_chunks_init();
        int32_t res = mtmd_tokenize_from_parts(e->mctx, chunks, parts_ptr.data(),
                                               parts_ptr.size(), /*add_special*/ true);
        // снимок нужен только токенизатору (готовит визуальные токены); выгружаем
        // до долгого encode — меньше пик ОЗУ, дальше живут только chunks
        mtmd_bitmap_free(media.bitmap);
        for (mtmd_bitmap * b : owned) mtmd_bitmap_free(b);
        if (res != 0) {
            LOGE("mtmd_tokenize_from_parts failed: %d", res);
            e->last_error = "сбой разбиения текста и картинки (код " + std::to_string(res) + ")";
            mtmd_input_chunks_free(chunks);
            failed = true;
            break;
        }

        e->st_load = now_ms() - t_all0; // сколько ушло на чтение, сжатие и токенизацию

        // по чанкам, а не одним вызовом: можно отмечать прогресс по токенам
        llama_pos n_past = 0;
        const size_t nchunks = mtmd_input_chunks_size(chunks);
        long long ptokens = 0, itokens = 0;
        for (size_t ci = 0; ci < nchunks; ci++) {
            const mtmd_input_chunk * ch = mtmd_input_chunks_get(chunks, ci);
            const long long nt = (long long) mtmd_input_chunk_get_n_tokens(ch);
            ptokens += nt;
            if (mtmd_input_chunk_get_type(ch) != MTMD_INPUT_CHUNK_TYPE_TEXT) itokens += nt;
        }
        e->st_ptok = ptokens;
        e->st_itok = itokens;
        // подробный режим просит 2048 токенов ответа, а снимок на 1024 токена плюс
        // запрос съедают половину контекста; если пользовательский запрос длиннее,
        // потолок урезаем до остатка n_ctx — иначе decode уходит за границу KV-кэша
        if (const int32_t room = llama_n_ctx(e->lctx) - (int32_t) ptokens - 4; nPredict > room) {
            nPredict = room > 0 ? room : 0;
            note_log("распознавание: потолок ответа урезан до " + std::to_string(nPredict)
                     + " токенов — остаток контекста");
        }
        e->prog_b = (int) (ptokens + nPredict);
        e->prog_a = 0;
        e->prog_phase = 2;
        // на снимке показываем отдельный этап: vision-кодировщик глотает минуту
        // без движения токенов, иначе прогресс «замирает» на первых числах
        long long done_tokens = 0;
        long long pic_ms = 0, txt_ms = 0; // суммарно по чанкам: снимок (encode+prefill) и текст
        for (size_t ci = 0; ci < nchunks; ci++) {
            const mtmd_input_chunk * ch = mtmd_input_chunks_get(chunks, ci);
            const bool is_text = mtmd_input_chunk_get_type(ch) == MTMD_INPUT_CHUNK_TYPE_TEXT;
            if (!is_text) {
                e->prog_phase = 1;
                e->prog_a = 0;
                e->prog_b = 0;
            }
            // почанковые строки в журнал: вылет посреди чанка раньше не называл
            // ничего (виден только «старт»), теперь по последним строкам видно,
            // на каком чанке (снимок или текст) всё оборвалось
            const long long cnt = (long long) mtmd_input_chunk_get_n_tokens(ch);
            char cln[128];
            snprintf(cln, sizeof cln, "распознавание: чанк %zu/%zu — %s, %lld токенов",
                     ci + 1, nchunks, is_text ? "текст" : "снимок", cnt);
            note_log(cln);
            const long long c0 = now_ms();
            res = mtmd_helper_eval_chunk_single(e->mctx, e->lctx, ch, n_past, 0, 2048,
                                                ci + 1 == nchunks, &n_past);
            const long long cd = now_ms() - c0;
            snprintf(cln, sizeof cln, "распознавание: чанк %zu/%zu готов за %lld мс",
                     ci + 1, nchunks, cd);
            note_log(cln);
            if (is_text) txt_ms += cd; else pic_ms += cd;
            if (res != 0) break;
            done_tokens += (long long) mtmd_input_chunk_get_n_tokens(ch);
            e->prog_a = (int) done_tokens;
            e->prog_b = (int) (ptokens + nPredict);
            e->prog_phase = 2;
        }
        mtmd_input_chunks_free(chunks);
        // время самого кодировщика — по окну его графа (колбэк на каждом узле);
        // остальное в чанках снимка — это предзаполнение визуальных токенов в LLM
        const long long enc_ms = (e->enc_t0_ms >= 0 && e->enc_t1_ms > e->enc_t0_ms)
                                 ? e->enc_t1_ms - e->enc_t0_ms : 0;
        e->st_enc = enc_ms;
        e->st_pre = (pic_ms > enc_ms ? pic_ms - enc_ms : 0) + txt_ms;
        char encnote[96];
        snprintf(encnote, sizeof(encnote), "распознавание: кодировщик снимка %lld мс", enc_ms);
        note_log(encnote);
        // профиль кодировщика в журнал: топ-5 типов узлов по времени — по нему
        // видно, какой операцией на этом телефоне мерзнет vision-граф
        // для прогресса («% обработки снимка») нужен объём графа ОДНОЙ картинки:
        // в режиме полос prof_nodes_total — сумма по всем чанкам снимка
        e->enc_nodes_last = (int) (e->prof_nodes_total / std::max<size_t>(1, n_img_chunks));
        if (enc_ms > 0 && !e->prof_ms.empty()) {
            std::vector<std::pair<std::string, long long>> top(e->prof_ms.begin(), e->prof_ms.end());
            std::sort(top.begin(), top.end(),
                      [](const auto & a, const auto & b) { return a.second > b.second; });
            std::string prof = "профиль кодировщика: " + std::to_string(e->prof_nodes_total)
                             + " узлов / " + std::to_string(enc_ms) + " мс — ";
            for (size_t i = 0; i < top.size() && i < 5; i++) {
                if (i) prof += ", ";
                prof += top[i].first + " " + std::to_string(top[i].second) + " мс × "
                      + std::to_string(e->prof_nodes[top[i].first]);
            }
            note_log(std::move(prof));
        }
        if (res != 0) {
            LOGE("prompt eval failed (cancelled?) res=%d", res);
            e->last_error = "модель не смогла обработать запрос (код " + std::to_string(res) + ") — вероятно, не хватило ОЗУ";
            failed = true;
            break;
        }

        // 5) сэмплирование: рекомендации производителя LFM3-VL — temp 0.1, top_k 50, penalty 1.1
        llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
        llama_sampler * smpl = llama_sampler_chain_init(sparams);
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(e->vocab), 64, 1.1f, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(50));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.1f));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist((uint32_t) std::time(nullptr)));

        long long gcnt = 0;
        const long long t_gen0 = now_ms();
        for (int i = 0; i < nPredict && !e->cancel; i++) {
            llama_token tok = llama_sampler_sample(smpl, e->lctx, -1);
            llama_sampler_accept(smpl, tok);
            if (llama_vocab_is_eog(e->vocab, tok)) break;
            gcnt++;

            char piece[128];
            int n = llama_token_to_piece(e->vocab, tok, piece, sizeof(piece), 0, false);
            if (n > 0) out.append(piece, n);

            llama_batch_ext_clear(e->dbatch);
            int32_t idx = llama_batch_ext_add_token(e->dbatch, 0, tok);
            if (idx < 0) { failed = true; break; }
            llama_pos p = n_past++;
            llama_batch_ext_set_pos(e->dbatch, idx, &p);
            llama_batch_ext_set_output_logits(e->dbatch, idx, true);
            if (llama_process(e->lctx, LLAMA_PROCESS_TYPE_DECODE, e->dbatch) != 0) {
                LOGE("decode failed (cancelled?)");
                if (!e->cancel.load()) e->last_error = "генерация текста сорвалась на " + std::to_string(i + 1) + "-м слове";
                failed = e->cancel.load();
                break;
            }
            e->prog_a += 1; // сгенерирован ещё один токен ответа
        }

        llama_sampler_free(smpl);
        e->st_gen = now_ms() - t_gen0;
        e->st_gtok = gcnt;
    } while (false);

    e->st_total = now_ms() - t_all0;
    LOGI("замеры: всего=%lld чтение=%lld кодировщик=%lld предзаполнение=%lld генерация=%lld мс; "
         "токены: снимок=%lld промпт=%lld ответ=%lld",
         (long long) e->st_total.load(), (long long) e->st_load.load(), (long long) e->st_enc.load(),
         (long long) e->st_pre.load(), (long long) e->st_gen.load(),
         (long long) e->st_itok.load(), (long long) e->st_ptok.load(), (long long) e->st_gtok.load());
    {
        char zamer[256];
        snprintf(zamer, sizeof(zamer),
                 "замеры: всего=%lld чтение=%lld кодировщик=%lld предзаполнение=%lld генерация=%lld мс;"
                 " токены: снимок=%lld промпт=%lld ответ=%lld",
                 (long long) e->st_total.load(), (long long) e->st_load.load(), (long long) e->st_enc.load(),
                 (long long) e->st_pre.load(), (long long) e->st_gen.load(),
                 (long long) e->st_itok.load(), (long long) e->st_ptok.load(), (long long) e->st_gtok.load());
        note_log(zamer);
    }
    // НАРЯДФОТО (сборка 32): снимок памяти по окончании распознавания — «подробно» генерирует
    // 565 с на 489 токенов; строка отличит деградацию из-за нехватки памяти/compression от
    // медленного пути расчёта.
    journal_mem_fd(g_journal_fd, "движок: память после распознавания:");

    if (e->cancel.load()) {
        note_log("распознавание: прервано — флаг отмены взведён");
        e->last_error = "операция отменена";
        return nullptr;
    }
    if (failed && out.empty()) return nullptr;

    // сборка 42: распознавание дожило до ответа — уровень GPU подтверждён делом,
    // закрепляем его до следующего перевооружения
    if (g_gpu_tier_active) write_gpu_state("start", g_gpu_tier_active);
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (arr) env->SetByteArrayRegion(arr, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

JNIEXPORT void JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeCancel(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (e) {
        // видно в журнале: отмену запросил владелец кнопкой, а не движок сам
        note_log("движок: отмена запрошена из интерфейса");
        e->cancel = true;
    }
}

// ход распознавания: (этап<<42) | (сделано<<21) | всего; 0,0,0 — идёт не распознавание
JNIEXPORT jlong JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeProgress(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return 0;
    const jlong phase = e->prog_phase.load(std::memory_order_relaxed);
    const jlong a = e->prog_a.load(std::memory_order_relaxed);
    const jlong b = e->prog_b.load(std::memory_order_relaxed);
    return (phase << 42) | (a << 21) | b;
}

// диагностика последнего прогона:
// [всего, чтение, кодировщик, предзаполнение, генерация, мс] + [токены снимка,
// промпта, ответа]; читается Kotlin после возврата nativeRecognize
JNIEXPORT jlongArray JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeStats(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return nullptr;
    const jlong v[8] = {
        (jlong) e->st_total.load(), (jlong) e->st_load.load(), (jlong) e->st_enc.load(),
        (jlong) e->st_pre.load(), (jlong) e->st_gen.load(),
        (jlong) e->st_itok.load(), (jlong) e->st_ptok.load(), (jlong) e->st_gtok.load(),
    };
    jlongArray arr = env->NewLongArray(8);
    if (arr) env->SetLongArrayRegion(arr, 0, 8, v);
    return arr;
}

// человекочитаемая причина последнего сбоя распознавания (null если сбоя не было)
JNIEXPORT jstring JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeLastError(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e || e->last_error.empty()) return nullptr;
    return env->NewStringUTF(e->last_error.c_str());
}

// журнал движка: строки llama/ggml/mtmd (выбор ускоряющих ядер, предупреждения)
// плюс наши метки этапов — Kotlin отдаёт его кнопке «Скопировать журнал»
JNIEXPORT jstring JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeEngineLog(JNIEnv * env, jobject /*thiz*/) {
    return env->NewStringUTF(engine_log_text().c_str());
}

// вызывается Kotlin сразу после загрузки библиотеки: путь папки ai — в него кладётся
// engine.log; файл НЕ чистим при запуске — смысл дискового журнала в том, чтобы после
// вылета рассказать, что было в предыдущем запуске. SIGSEGV не перехватываем: им
// заведует ART (обычные Java-исключения), глушить его нельзя.
JNIEXPORT void JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeSetPaths(JNIEnv * env, jobject /*thiz*/, jstring dir) {
    const char * d = env->GetStringUTFChars(dir, nullptr);
    snprintf(g_journal_path, sizeof(g_journal_path), "%s/engine.log", d);
    env->ReleaseStringUTFChars(dir, d);
    static std::once_flag once;
    std::call_once(once, [] {
        if (g_journal_fd < 0 && g_journal_path[0]) {
            g_journal_fd = open(g_journal_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        }
        // сборка 21: системные проверки — Scudo (аллокатор кучи), stack-smash, fortify
        // — сообщают причину и зовут abort(), а текст пишут ТОЛЬКО в stderr; на Android
        // stderr никуда не девается, отсюда все «сигнал 6 без единого слова». Перенаправляем
        // stderr в файл журнала: причина вылета станет читаемой строкой (dup2 — копия того
        // же fd, записи интерлейвятся с журналом — это нормально)
        if (g_journal_fd >= 0) {
            dup2(g_journal_fd, STDERR_FILENO);
        }
        // базовые адреса либ ловим сразу при старте — в обработчике сигнала
        // dl_iterate_phdr небезопасен (см. комментарий у record_lib_bases)
        record_lib_bases();
        static stack_t ss;
        static char altstack[64 * 1024];
        memset(&ss, 0, sizeof(ss));
        ss.ss_sp = altstack; ss.ss_size = sizeof(altstack); ss.ss_flags = 0;
        sigaltstack(&ss, nullptr);
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_sigaction = crash_handler;
        sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
        sigemptyset(&sa.sa_mask);
        for (int s : {SIGABRT, SIGBUS, SIGILL, SIGFPE}) {  // GGML_ASSERT -> abort -> SIGABRT
            sigaction(s, &sa, nullptr);
        }
        // сборка 40: SIGSEGV ставим с сохранением прежнего обработчика (ART/debuggerd);
        // сам обработчик решает — писать дамп (явно нативный вылет) или молча вернуть
        // сигнал системе (Java null-проверки). См. комментарий в начале crash_handler.
        if (sigaction(SIGSEGV, &sa, &g_prev_segv) == 0) g_segv_prev_installed = true;
        // проверка ggml_assert падает в abort(), а её текст пишет только в stderr —
        // на телефоне он никуда не доходит, и вылет выглядит «немаем»: сигнал 6 без
        // единой строки. Ставим свой колбэк ggml: перед abort() сообщение (файл,
        // строка, текст проверки) попадёт в журнал — вылет станет названным.
        // пишем сырым write() в открытый fd и сразу добавляем замер памяти:
        // сборка 18 потеряла строку сбоя на диске именно из-за fopen/fputs, которым
        // к моменту вылета уже не хватило кучи (строка самого вылета при этом дошла —
        // обработчик сигналов пишет без памяти)
        ggml_set_abort_callback([](const char * msg) {
            static const char pre[] = "СБОЙ ПРОВЕРКИ ДВИЖКА: ";
            journal_raw(pre, sizeof(pre) - 1, msg, strlen(msg));
            journal_mem_fd(g_journal_fd, "память в момент сбоя проверки:");
            try { ring_add(std::string(pre) + msg); } catch (...) {}
        });
        // необработанное C++ исключение = terminate() -> abort(): без этой строки
        // такой вылет тоже молчал бы (исключения llama.cpp обычно перехватывает
        // сам, но сбойные места вне её ловушек теперь тоже видны в журнале)
        std::set_terminate([] {
            static const char t[] = "СБОЙ C++: необработанное исключение";
            journal_raw(t, sizeof(t) - 1);
            if (auto ep = std::current_exception()) {
                try { std::rethrow_exception(ep); }
                catch (const std::exception & ex) {
                    static const char w[] = "СБОЙ C++ what(): ";
                    const char * m = ex.what();
                    journal_raw(w, sizeof(w) - 1, m, strlen(m));
                    journal_mem_fd(g_journal_fd, "память в момент сбоя C++:");
                    try { ring_add(std::string(w) + m); } catch (...) {}
                }
                catch (...) {}
            }
            abort();
        });
        note_log("=== запуск приложения: журнал движка дублируется на диск (сборка " NARYAD_BUILD ") ===");
    });
}

// человекочитаемая причина последнего сбоя загрузки движка в ОЗУ
JNIEXPORT jstring JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeInitError(JNIEnv * env, jobject /*thiz*/) {
    if (g_init_error.empty()) return nullptr;
    return env->NewStringUTF(g_init_error.c_str());
}

JNIEXPORT void JNICALL
Java_ru_zavod_naryadfoto_AiEngine_nativeUnload(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return;
    note_log("движок: выгрузка модели из памяти");
    e->cancel = true;
    // дождаться завершения распознавания, иначе free уронит процесс
    while (e->busy.load()) {
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    if (e->dbatch) llama_batch_ext_free(e->dbatch);
    if (e->mctx) mtmd_free(e->mctx);
    if (e->lctx) llama_free(e->lctx);
    if (e->model) llama_model_free(e->model);
    delete e;
}

} // extern "C"
