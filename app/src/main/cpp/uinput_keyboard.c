/*
 * EdgeKeys native helper - virtual keyboard via Linux uinput.
 *
 * Runs as root (launched through Magisk "su" by the EdgeKeys app).
 * Responsibilities:
 *   - create a virtual USB keyboard device on /dev/uinput
 *   - serve the v1 line protocol to the Android app over stdin/stdout
 *     (--stdio, the transport the app uses) or an abstract Unix socket
 *   - translate line commands into EV_KEY/EV_SYN input events
 *   - release every held key when the client disconnects, on SIGTERM/SIGINT/
 *     SIGHUP, or when the parent (su) dies / stdin closes
 *   - destroy the virtual device on shutdown
 *
 * Wire protocol (UTF-8, '\n' terminated lines, one command per line):
 *   app -> helper:
 *     KEYDOWN <linux-keycode>   press a key (duplicate downs are ignored)
 *     KEYUP <linux-keycode>     release a key (stray ups are ignored)
 *     RELEASEALL                release every held key
 *     REPEATCFG <delay> <rate>  autorepeat config in ms, "0 0" disables
 *     PING                      liveness probe
 *     STATUS                    query device state
 *     EXIT                      clean shutdown
 *   helper -> app:
 *     OK / PONG / READY ... / BYE / NODEVICE / ERR <reason>
 *
 * Transport: by default the protocol runs over an abstract Unix domain
 * socket ("dev.edgekeys.helper.v1"). With "--stdio" the exact same protocol
 * runs over stdin/stdout instead - that is the transport the EdgeKeys app
 * uses (see RootManager.kt): it needs no extra SELinux policy surface, and
 * stdin EOF doubles as an app-death detector.
 *
 * Build note: this file is compiled by CMake into an executable named
 * "libedgekeys_helper.so" so that the Android Gradle Plugin packages it as a
 * native library and it gets extracted to nativeLibraryDir (see RootManager).
 */

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <linux/input.h>
#include <linux/uinput.h>

#define EK_SOCKET_NAME    "dev.edgekeys.helper.v1"
#define EK_UINPUT_PATH    "/dev/uinput"
#define EK_MAX_CODE       0xFFu   /* highest Linux keycode we register */
#define EK_LINE_MAX       128

/*
 * Kernel-ABI-stable input_event layout. "long" matches the kernel's long on
 * every ABI we build for (arm64: 64-bit, armeabi-v7a/x86: 32-bit), which keeps
 * the struct size identical to what the kernel expects even though bionic's
 * time_t may be 64-bit on 32-bit ABIs.
 */
struct ek_event {
    long  tv_sec;
    long  tv_usec;
    __u16 type;
    __u16 code;
    __s32 value;
};

/*
 * Legacy write()-based setup struct (exact kernel ABI, 1116 bytes).
 * Kept local because recent uapi headers no longer declare it, while old
 * kernels (our 4.9 target) still support the write() fallback.
 */
struct ek_uinput_user_setup {
    char              name[80];
    struct input_id   id;
    __u32             ff_effects_max;
    __u32             absmax[64];
    __u32             absmin[64];
    __u32             absfuzz[64];
    __u32             absflat[64];
};

/* Standard US keyboard + keypad + nav + F-keys. Must stay in sync with
 * KeyMap.kt. */
static const unsigned short ek_keys[] = {
    KEY_ESC, KEY_1, KEY_2, KEY_3, KEY_4, KEY_5, KEY_6, KEY_7, KEY_8, KEY_9, KEY_0,
    KEY_MINUS, KEY_EQUAL, KEY_BACKSPACE, KEY_TAB,
    KEY_Q, KEY_W, KEY_E, KEY_R, KEY_T, KEY_Y, KEY_U, KEY_I, KEY_O, KEY_P,
    KEY_LEFTBRACE, KEY_RIGHTBRACE, KEY_ENTER, KEY_LEFTCTRL,
    KEY_A, KEY_S, KEY_D, KEY_F, KEY_G, KEY_H, KEY_J, KEY_K, KEY_L,
    KEY_SEMICOLON, KEY_APOSTROPHE, KEY_GRAVE, KEY_LEFTSHIFT, KEY_BACKSLASH,
    KEY_Z, KEY_X, KEY_C, KEY_V, KEY_B, KEY_N, KEY_M,
    KEY_COMMA, KEY_DOT, KEY_SLASH, KEY_RIGHTSHIFT, KEY_KPASTERISK, KEY_LEFTALT,
    KEY_SPACE, KEY_CAPSLOCK,
    KEY_F1, KEY_F2, KEY_F3, KEY_F4, KEY_F5, KEY_F6,
    KEY_F7, KEY_F8, KEY_F9, KEY_F10, KEY_F11, KEY_F12,
    KEY_NUMLOCK, KEY_SCROLLLOCK,
    KEY_KP7, KEY_KP8, KEY_KP9, KEY_KPMINUS,
    KEY_KP4, KEY_KP5, KEY_KP6, KEY_KPPLUS,
    KEY_KP1, KEY_KP2, KEY_KP3, KEY_KP0, KEY_KPDOT,
    KEY_KPENTER, KEY_RIGHTCTRL, KEY_RIGHTALT, KEY_KPSLASH,
    KEY_HOME, KEY_UP, KEY_PAGEUP, KEY_LEFT, KEY_RIGHT,
    KEY_END, KEY_DOWN, KEY_PAGEDOWN, KEY_INSERT, KEY_DELETE,
};
#define EK_KEY_COUNT (sizeof(ek_keys) / sizeof(ek_keys[0]))

static int ek_ufd       = -1;
static int ek_listen_fd = -1;
static int ek_client_fd = -1;
static int ek_stdio     = 0;    /* --stdio: protocol over stdin/stdout */
static int ek_sig_pipe[2] = { -1, -1 };
static volatile sig_atomic_t ek_stop = 0;

static unsigned char ek_key_ok[EK_MAX_CODE + 1];
static unsigned char ek_held[EK_MAX_CODE + 1];
static long long ek_next_repeat[EK_MAX_CODE + 1];
static int ek_rep_delay_ms = 0;     /* 0 disables autorepeat */
static int ek_rep_interval_ms = 0;

static char ek_line[EK_LINE_MAX];
static size_t ek_line_len = 0;

static long long ek_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int ek_send(int fd, const char *s)
{
    size_t n = strlen(s);
    ssize_t w = write(fd, s, n);
    return (w == (ssize_t)n) ? 0 : -1;
}

/* Startup/diagnostic lines: stdout carries the wire protocol in stdio mode,
 * so info lines are routed to stderr there. */
static void ek_info(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    if (ek_stdio)
        vfprintf(stderr, fmt, ap);
    else
        printf(fmt, ap);
    va_end(ap);
}

static int ek_emit(__u16 type, __u16 code, __s32 value)
{
    struct ek_event ev;
    struct timeval tv;

    if (ek_ufd < 0)
        return -1;

    gettimeofday(&tv, NULL);

    memset(&ev, 0, sizeof(ev));
    ev.tv_sec  = (long)tv.tv_sec;
    ev.tv_usec = (long)tv.tv_usec;
    ev.type  = type;
    ev.code  = code;
    ev.value = value;
    if (write(ek_ufd, &ev, sizeof(ev)) != (ssize_t)sizeof(ev))
        return -1;

    /* EV_SYN after every input event, as required. */
    memset(&ev, 0, sizeof(ev));
    ev.tv_sec  = (long)tv.tv_sec;
    ev.tv_usec = (long)tv.tv_usec;
    ev.type  = EV_SYN;
    ev.code  = SYN_REPORT;
    ev.value = 0;
    if (write(ek_ufd, &ev, sizeof(ev)) != (ssize_t)sizeof(ev))
        return -1;

    return 0;
}

static void ek_release_all(void)
{
    int i;
    for (i = 0; i <= (int)EK_MAX_CODE; i++) {
        if (ek_held[i]) {
            ek_held[i] = 0;
            ek_next_repeat[i] = 0;
            if (ek_emit(EV_KEY, (unsigned short)i, 0) != 0) {
                fprintf(stderr, "FATAL: release emit failed: %s\n", strerror(errno));
                ek_stop = 1;
                return;
            }
        }
    }
}

static void ek_on_signal(int sig)
{
    (void)sig;
    ek_stop = 1;
    if (ek_sig_pipe[1] >= 0) {
        char c = 'x';
        ssize_t w = write(ek_sig_pipe[1], &c, 1);
        (void)w;
    }
}

static int ek_setup_uinput(void)
{
    int fd, i;
    struct uinput_setup us;
    const char *name = "EdgeKeys Virtual Keyboard";

    fd = open(EK_UINPUT_PATH, O_RDWR);
    if (fd < 0) {
        fprintf(stderr, "FATAL: cannot open %s: %s\n", EK_UINPUT_PATH, strerror(errno));
        return -1;
    }

    if (ioctl(fd, UI_SET_EVBIT, EV_KEY) < 0 ||
        ioctl(fd, UI_SET_EVBIT, EV_SYN) < 0 ||
        ioctl(fd, UI_SET_EVBIT, EV_REP) < 0) {
        fprintf(stderr, "FATAL: UI_SET_EVBIT failed: %s\n", strerror(errno));
        close(fd);
        return -1;
    }

    for (i = 0; i < (int)EK_KEY_COUNT; i++) {
        unsigned short c = ek_keys[i];
        if (c <= EK_MAX_CODE)
            ek_key_ok[c] = 1;
        if (ioctl(fd, UI_SET_KEYBIT, c) < 0) {
            fprintf(stderr, "FATAL: UI_SET_KEYBIT %u failed: %s\n", c, strerror(errno));
            close(fd);
            return -1;
        }
    }

    memset(&us, 0, sizeof(us));
    us.id.bustype = BUS_USB;
    us.id.vendor  = 0x454B; /* "EK" */
    us.id.product = 0x454B;
    us.id.version = 1;
    strncpy(us.name, name, sizeof(us.name) - 1);

    /* Modern setup first, legacy write() fallback for older kernels. */
    if (ioctl(fd, UI_DEV_SETUP, &us) < 0) {
        struct ek_uinput_user_setup legacy;
        memset(&legacy, 0, sizeof(legacy));
        strncpy(legacy.name, name, sizeof(legacy.name) - 1);
        legacy.id = us.id;
        legacy.ff_effects_max = 0;
        if (write(fd, &legacy, sizeof(legacy)) != (ssize_t)sizeof(legacy)) {
            fprintf(stderr, "FATAL: uinput setup failed: %s\n", strerror(errno));
            close(fd);
            return -1;
        }
    }

    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        fprintf(stderr, "FATAL: UI_DEV_CREATE failed: %s\n", strerror(errno));
        close(fd);
        return -1;
    }

    ek_ufd = fd;

#ifdef UI_GET_SYSNAME
    {
        char sysname[32];
        long len = ioctl(fd, UI_GET_SYSNAME(sizeof(sysname)), sysname);
        if (len >= 0)
            ek_info("DEVICE %s", sysname);
    }
#endif
    printf("READY edgekeys-helper v1\n");
    return 0;
}

static void ek_destroy_uinput(void)
{
    if (ek_ufd >= 0) {
        ioctl(ek_ufd, UI_DEV_DESTROY);
        close(ek_ufd);
        ek_ufd = -1;
    }
}

static int ek_setup_socket(void)
{
    struct sockaddr_un addr;
    socklen_t len;
    int fd;

    fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        fprintf(stderr, "FATAL: socket(): %s\n", strerror(errno));
        return -1;
    }

    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0'; /* abstract namespace */
    strncpy(addr.sun_path + 1, EK_SOCKET_NAME, sizeof(addr.sun_path) - 2);
    len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(EK_SOCKET_NAME));

    if (bind(fd, (struct sockaddr *)&addr, len) < 0) {
        fprintf(stderr, "FATAL: bind abstract socket \"%s\" failed: %s\n",
                EK_SOCKET_NAME, strerror(errno));
        close(fd);
        return -1;
    }
    if (listen(fd, 2) < 0) {
        fprintf(stderr, "FATAL: listen(): %s\n", strerror(errno));
        close(fd);
        return -1;
    }
    ek_listen_fd = fd;
    return 0;
}

static void ek_drop_client(const char *why)
{
    if (ek_client_fd >= 0) {
        ek_release_all(); /* never leave stuck keys behind */
        if (!ek_stdio)
            close(ek_client_fd);
        ek_client_fd = -1;
    }
    ek_line_len = 0;
    ek_info("CLIENT %s", why);
}

static void ek_handle_line(char *line)
{
    char *end;
    long code;
    int d1, d2;
    size_t len;

    while (*line == ' ' || *line == '\t')
        line++;
    len = strlen(line);
    while (len > 0 && (line[len - 1] == ' ' || line[len - 1] == '\t'))
        line[--len] = '\0';
    if (len == 0)
        return;

    if (strncmp(line, "KEYDOWN ", 8) == 0) {
        code = strtol(line + 8, &end, 10);
        if (*end != '\0' || code < 0 || code > (long)EK_MAX_CODE || !ek_key_ok[code]) {
            ek_send(ek_client_fd, "ERR bad code\n");
            return;
        }
        if (ek_held[code]) { /* no duplicate key-down */
            ek_send(ek_client_fd, "OK\n");
            return;
        }
        if (ek_emit(EV_KEY, (unsigned short)code, 1) != 0) {
            fprintf(stderr, "FATAL: keydown emit failed: %s\n", strerror(errno));
            ek_send(ek_client_fd, "ERR emit\n");
            ek_stop = 1;
            return;
        }
        ek_held[code] = 1;
        ek_next_repeat[code] = (ek_rep_delay_ms > 0) ? (ek_now_ms() + ek_rep_delay_ms) : 0;
        ek_send(ek_client_fd, "OK\n");
    } else if (strncmp(line, "KEYUP ", 6) == 0) {
        code = strtol(line + 6, &end, 10);
        if (*end != '\0' || code < 0 || code > (long)EK_MAX_CODE || !ek_key_ok[code]) {
            ek_send(ek_client_fd, "ERR bad code\n");
            return;
        }
        if (!ek_held[code]) { /* ignore stray key-up */
            ek_send(ek_client_fd, "OK\n");
            return;
        }
        ek_held[code] = 0;
        ek_next_repeat[code] = 0;
        if (ek_emit(EV_KEY, (unsigned short)code, 0) != 0) {
            fprintf(stderr, "FATAL: keyup emit failed: %s\n", strerror(errno));
            ek_send(ek_client_fd, "ERR emit\n");
            ek_stop = 1;
            return;
        }
        ek_send(ek_client_fd, "OK\n");
    } else if (strcmp(line, "RELEASEALL") == 0) {
        ek_release_all();
        ek_send(ek_client_fd, "OK\n");
    } else if (strcmp(line, "PING") == 0) {
        ek_send(ek_client_fd, "PONG\n");
    } else if (strcmp(line, "STATUS") == 0) {
        ek_send(ek_client_fd, ek_ufd >= 0 ? "READY uinput ok\n" : "NODEVICE\n");
    } else if (strcmp(line, "EXIT") == 0) {
        ek_send(ek_client_fd, "BYE\n");
        ek_stop = 1;
    } else if (strncmp(line, "REPEATCFG ", 10) == 0) {
        if (sscanf(line + 10, "%d %d", &d1, &d2) == 2 && d1 >= 0 && d2 >= 0) {
            ek_rep_delay_ms = d1;
            ek_rep_interval_ms = (d1 > 0 && d2 > 0) ? d2 : 0;
            ek_send(ek_client_fd, "OK\n");
        } else {
            ek_send(ek_client_fd, "ERR repeatcfg\n");
        }
    } else {
        ek_send(ek_client_fd, "ERR unknown command\n");
    }
}

static void ek_append_and_process(const char *data, size_t n)
{
    size_t i;
    for (i = 0; i < n && !ek_stop; i++) {
        char c = data[i];
        if (c == '\n') {
            ek_line[ek_line_len] = '\0';
            ek_handle_line(ek_line);
            ek_line_len = 0;
        } else if (c != '\r') {
            if (ek_line_len + 1 >= sizeof(ek_line)) {
                ek_send(ek_client_fd, "ERR line too long\n");
                ek_line_len = 0;
            } else {
                ek_line[ek_line_len++] = c;
            }
        }
    }
}

static int ek_poll_timeout(void)
{
    long long now, best = -1;
    int i;
    if (ek_rep_interval_ms <= 0)
        return -1; /* block indefinitely, no busy loop */
    now = ek_now_ms();
    for (i = 0; i <= (int)EK_MAX_CODE; i++) {
        if (ek_held[i] && ek_next_repeat[i] > 0) {
            if (best < 0 || ek_next_repeat[i] < best)
                best = ek_next_repeat[i];
        }
    }
    if (best < 0)
        return -1;
    {
        long long dt = best - now;
        if (dt < 1)
            return 1;
        if (dt > 1000)
            return 1000;
        return (int)dt;
    }
}

static void ek_do_repeats(void)
{
    long long now;
    int i;
    if (ek_rep_interval_ms <= 0)
        return;
    now = ek_now_ms();
    for (i = 0; i <= (int)EK_MAX_CODE; i++) {
        if (ek_held[i] && ek_next_repeat[i] > 0 && ek_next_repeat[i] <= now) {
            if (ek_emit(EV_KEY, (unsigned short)i, 2) != 0) {
                fprintf(stderr, "FATAL: repeat emit failed: %s\n", strerror(errno));
                ek_stop = 1;
                return;
            }
            ek_next_repeat[i] = now + ek_rep_interval_ms;
        }
    }
}

int main(int argc, char **argv)
{
    pid_t ppid_before;
    struct sigaction sa;
    int i;

    setvbuf(stdout, NULL, _IOLBF, 0);

    for (i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--stdio") == 0)
            ek_stdio = 1;
    }

    /* Die with the su parent so the virtual device never outlives the app. */
    ppid_before = getppid();
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (getppid() != ppid_before)
        return 20; /* parent already died during startup */

    if (pipe(ek_sig_pipe) != 0) {
        fprintf(stderr, "FATAL: pipe(): %s\n", strerror(errno));
        return 2;
    }
    for (i = 0; i < 2; i++) {
        int flags = fcntl(ek_sig_pipe[i], F_GETFL, 0);
        fcntl(ek_sig_pipe[i], F_SETFL, flags | O_NONBLOCK);
    }

    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = ek_on_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    if (ek_setup_uinput() != 0)
        return 3;
    if (ek_stdio) {
        /* Protocol runs over stdin/stdout; no listener, no client fd. */
        ek_client_fd = STDOUT_FILENO;
    } else {
        if (ek_setup_socket() != 0) {
            ek_destroy_uinput();
            return 4;
        }
        ek_info("LISTENING %s", EK_SOCKET_NAME);
    }

    while (!ek_stop) {
        struct pollfd fds[5];
        int nfds = 0;
        int sig_i = -1, in_i = -1, listen_i = -1, client_i = -1;
        int timeout = ek_poll_timeout();
        int r;

        sig_i = nfds;    fds[nfds].fd = ek_sig_pipe[0]; fds[nfds].events = POLLIN; fds[nfds].revents = 0; nfds++;
        in_i = nfds;     fds[nfds].fd = STDIN_FILENO;   fds[nfds].events = POLLIN; fds[nfds].revents = 0; nfds++;
        if (!ek_stdio) {
            listen_i = nfds; fds[nfds].fd = ek_listen_fd;   fds[nfds].events = POLLIN; fds[nfds].revents = 0; nfds++;
            if (ek_client_fd >= 0) {
                client_i = nfds; fds[nfds].fd = ek_client_fd; fds[nfds].events = POLLIN; fds[nfds].revents = 0; nfds++;
            }
        }

        r = poll(fds, (nfds_t)nfds, timeout);
        if (r < 0) {
            if (errno == EINTR)
                continue;
            fprintf(stderr, "FATAL: poll: %s\n", strerror(errno));
            break;
        }

        if (sig_i >= 0 && (fds[sig_i].revents & POLLIN))
            ek_stop = 1;
        if (in_i >= 0 && (fds[in_i].revents & (POLLHUP | POLLERR))) {
            ek_stop = 1; /* app process died -> release keys and exit */
        } else if (in_i >= 0 && (fds[in_i].revents & POLLIN)) {
            char tmp[256];
            ssize_t n = read(STDIN_FILENO, tmp, sizeof(tmp));
            if (n == 0) {
                ek_stop = 1; /* stdin EOF -> release keys and exit */
            } else if (n > 0 && ek_stdio) {
                ek_append_and_process(tmp, (size_t)n);
            }
        }

        if (!ek_stop && listen_i >= 0 && (fds[listen_i].revents & POLLIN)) {
            int cfd = accept(ek_listen_fd, NULL, NULL);
            if (cfd >= 0) {
                int fl = fcntl(cfd, F_GETFL, 0);
                fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
                if (ek_client_fd >= 0)
                    ek_drop_client("replaced");
                ek_client_fd = cfd;
                ek_line_len = 0;
                ek_release_all(); /* safety: start clean */
                ek_send(cfd, "READY edgekeys-helper v1\n");
                ek_info("CLIENT connected");
            }
        }

        if (!ek_stop && client_i >= 0 &&
            (fds[client_i].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            char tmp[256];
            ssize_t n = read(ek_client_fd, tmp, sizeof(tmp));
            if (n > 0) {
                ek_append_and_process(tmp, (size_t)n);
            } else if (n == 0) {
                ek_drop_client("disconnected");
            } else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                ek_drop_client("error");
            } else if ((fds[client_i].revents & (POLLHUP | POLLERR)) != 0) {
                ek_drop_client("hung up");
            }
        }

        if (!ek_stop)
            ek_do_repeats();
    }

    ek_release_all();
    ek_destroy_uinput();
    if (ek_client_fd >= 0 && !ek_stdio)
        close(ek_client_fd);
    if (ek_listen_fd >= 0)
        close(ek_listen_fd);
    printf("BYE\n");
    return 0;
}
