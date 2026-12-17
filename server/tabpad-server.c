#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <systemd/sd-bus.h>
#include <unistd.h>
#include <time.h>

static int stats_enabled = 0;

static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000ULL);
}

typedef struct {
    uint64_t last_us;
    uint32_t count;
    uint32_t bursts;
    uint32_t stalls;
    double sum_ms;
    double min_ms;
    double max_ms;
} FrameStats;

static void stats_record_frame(FrameStats *fs, const char *src, uint8_t fingers) {
    if (!stats_enabled) return;
    uint64_t t = now_us();
    if (fingers == 0) {
        fs->last_us = 0;
        return;
    }
    if (fs->last_us != 0) {
        double dt = (double)(t - fs->last_us) / 1000.0;
        if (dt < 500.0) { /* ignore pauses between gestures */
            if (fs->count == 0 || dt < fs->min_ms) fs->min_ms = dt;
            if (dt > fs->max_ms) fs->max_ms = dt;
            fs->sum_ms += dt;
            if (dt < 2.0) fs->bursts++;
            if (dt > 25.0) fs->stalls++;
            fs->count++;
            if (fs->count >= 120) {
                printf("[tabpad-stats] %s: n=%u avg=%.2fms min=%.2fms max=%.2fms bursts(<2ms)=%u stalls(>25ms)=%u\n",
                       src, fs->count, fs->sum_ms / fs->count, fs->min_ms, fs->max_ms, fs->bursts, fs->stalls);
                fflush(stdout);
                fs->count = 0; fs->bursts = 0; fs->stalls = 0;
                fs->sum_ms = 0; fs->min_ms = 0; fs->max_ms = 0;
            }
        }
    }
    fs->last_us = t;
}


#define MAX_SLOTS 10
#define MAX_X 4095
#define MAX_Y 2559
#define RES_UNITS_PER_MM 26  /* ~157mm x 98mm virtual touchpad */
#define DEFAULT_PORT 6969
#define PROTO_MAGIC 0x54
#define PROTO_RGB_SYNC 0x55
#define PROTO_VERSION 1
#define PROTO_MEDIA_COUNT 0xFE
#define PROTO_DISCOVER_COUNT 0xFD
#define PROTO_PING_COUNT 0xFF
#define PROTO_DISCOVER_REPLY 0x56
#define DEFAULT_UDP_PORT 6970
#define MEDIA_VOL_UP 1
#define MEDIA_VOL_DOWN 2
#define MEDIA_MUTE 3
#define MAX_BATCH_EVENTS 96

#define TABPAD_BT_UUID "7a01b2c3-4d5e-6f70-8a9b-0c1d2e3f4a5b"
#define TABPAD_BT_PROFILE_PATH "/com/tabpad/Profile1"
#define TABPAD_BT_CHANNEL 22

#define OPENRGB_PORT 6742
#define OPENRGB_PROTO_VER 3
#define ORGB_PKT_REQ_COUNT 0
#define ORGB_PKT_REQ_DATA 1
#define ORGB_PKT_REQ_PROTO_VER 40
#define ORGB_PKT_SET_CLIENT_NAME 50

#define RGB_SYNC_OFF 0
#define RGB_SYNC_STATIC 1
#define RGB_SYNC_BREATHING 2
#define RGB_SYNC_RAINBOW 3
#define RGB_SYNC_UNAVAIL 0xFF

static volatile sig_atomic_t running = 1;

static int global_ufd = -1;
static int global_mfd = -1;

static pthread_mutex_t tx_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t uinput_mtx = PTHREAD_MUTEX_INITIALIZER;
static int active_client_fd = -1;
static int global_udp_fd = -1;
static struct sockaddr_in active_udp_peer;
static int has_udp_peer = 0;
static uint8_t cur_rgb_state[4] = { RGB_SYNC_UNAVAIL, 0, 0, 0 };

static void handle_sig(int sig) {
    (void)sig;
    running = 0;
}

static void send_client_bytes(int fd, const void *buf, size_t len) {
    pthread_mutex_lock(&tx_mtx);
    if (fd >= 0 && fd == active_client_fd) {
        ssize_t unused = send(fd, buf, len, MSG_NOSIGNAL);
        (void)unused;
    }
    pthread_mutex_unlock(&tx_mtx);
}

static void broadcast_rgb_state(uint8_t mode, uint8_t r, uint8_t g, uint8_t b, int force) {
    pthread_mutex_lock(&tx_mtx);
    int changed = force ||
        cur_rgb_state[0] != mode ||
        cur_rgb_state[1] != r ||
        cur_rgb_state[2] != g ||
        cur_rgb_state[3] != b;
    cur_rgb_state[0] = mode;
    cur_rgb_state[1] = r;
    cur_rgb_state[2] = g;
    cur_rgb_state[3] = b;
    if (changed) {
        uint8_t pkt[6] = { PROTO_RGB_SYNC, PROTO_VERSION, mode, r, g, b };
        if (active_client_fd >= 0) {
            ssize_t unused = send(active_client_fd, pkt, sizeof(pkt), MSG_NOSIGNAL);
            (void)unused;
        }
        if (has_udp_peer && global_udp_fd >= 0) {
            ssize_t unused = sendto(global_udp_fd, pkt, sizeof(pkt), MSG_NOSIGNAL,
                                    (struct sockaddr *)&active_udp_peer, sizeof(active_udp_peer));
            (void)unused;
        }
    }
    pthread_mutex_unlock(&tx_mtx);
}

/* ---------- OpenRGB SDK v3 minimal client ---------- */
typedef struct {
    const uint8_t *p;
    size_t rem;
} Cursor;

static int cur_u16(Cursor *c, uint16_t *out) {
    if (c->rem < 2) return 0;
    *out = (uint16_t)(c->p[0] | ((uint16_t)c->p[1] << 8));
    c->p += 2; c->rem -= 2;
    return 1;
}

static int cur_u32(Cursor *c, uint32_t *out) {
    if (c->rem < 4) return 0;
    *out = (uint32_t)c->p[0] | ((uint32_t)c->p[1] << 8) |
           ((uint32_t)c->p[2] << 16) | ((uint32_t)c->p[3] << 24);
    c->p += 4; c->rem -= 4;
    return 1;
}

static int cur_skip(Cursor *c, size_t n) {
    if (c->rem < n) return 0;
    c->p += n; c->rem -= n;
    return 1;
}

static int cur_str(Cursor *c, char *dst, size_t dst_sz) {
    uint16_t len = 0;
    if (!cur_u16(c, &len) || c->rem < len) return 0;
    if (dst && dst_sz > 0) {
        size_t copy_n = len < dst_sz - 1 ? len : dst_sz - 1;
        memcpy(dst, c->p, copy_n);
        dst[copy_n] = '\0';
    }
    c->p += len; c->rem -= len;
    return 1;
}

static int contains_icase(const char *hay, const char *needle) {
    size_t nlen = strlen(needle);
    if (nlen == 0) return 1;
    for (const char *h = hay; *h; h++) {
        size_t i = 0;
        while (i < nlen && h[i] && tolower((unsigned char)h[i]) == tolower((unsigned char)needle[i])) {
            i++;
        }
        if (i == nlen) return 1;
    }
    return 0;
}

static int read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n == 0) return 0;
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        got += (size_t)n;
    }
    return 1;
}

static int orgb_send(int fd, uint32_t dev_idx, uint32_t pkt_id, const void *data, uint32_t data_len) {
    uint8_t hdr[16];
    memcpy(hdr, "ORGB", 4);
    hdr[4] = dev_idx & 0xFF; hdr[5] = (dev_idx >> 8) & 0xFF; hdr[6] = (dev_idx >> 16) & 0xFF; hdr[7] = (dev_idx >> 24) & 0xFF;
    hdr[8] = pkt_id & 0xFF; hdr[9] = (pkt_id >> 8) & 0xFF; hdr[10] = (pkt_id >> 16) & 0xFF; hdr[11] = (pkt_id >> 24) & 0xFF;
    hdr[12] = data_len & 0xFF; hdr[13] = (data_len >> 8) & 0xFF; hdr[14] = (data_len >> 16) & 0xFF; hdr[15] = (data_len >> 24) & 0xFF;
    if (send(fd, hdr, 16, MSG_NOSIGNAL) != 16) return 0;
    if (data_len > 0 && send(fd, data, data_len, MSG_NOSIGNAL) != (ssize_t)data_len) return 0;
    return 1;
}

static int orgb_recv(int fd, uint8_t **out_data, uint32_t *out_len) {
    uint8_t hdr[16];
    if (read_exact(fd, hdr, 16) <= 0) return 0;
    if (memcmp(hdr, "ORGB", 4) != 0) return 0;
    uint32_t len = (uint32_t)hdr[12] | ((uint32_t)hdr[13] << 8) |
                   ((uint32_t)hdr[14] << 16) | ((uint32_t)hdr[15] << 24);
    if (len > 1024 * 1024) return 0;
    uint8_t *buf = NULL;
    if (len > 0) {
        buf = malloc(len);
        if (!buf) return 0;
        if (read_exact(fd, buf, len) <= 0) {
            free(buf);
            return 0;
        }
    }
    *out_data = buf;
    *out_len = len;
    return 1;
}

static int parse_orgb_controller(const uint8_t *data, size_t len, uint32_t proto,
                                 uint8_t *out_mode, uint8_t *out_r, uint8_t *out_g, uint8_t *out_b) {
    Cursor c = { data, len };
    uint32_t tmp32 = 0;
    uint16_t num_modes = 0;
    uint32_t active_mode = 0;

    if (!cur_u32(&c, &tmp32)) return 0;
    if (!cur_u32(&c, &tmp32)) return 0;
    if (!cur_str(&c, NULL, 0)) return 0;
    if (proto >= 1 && !cur_str(&c, NULL, 0)) return 0;
    if (!cur_str(&c, NULL, 0)) return 0;
    if (!cur_str(&c, NULL, 0)) return 0;
    if (!cur_str(&c, NULL, 0)) return 0;
    if (!cur_str(&c, NULL, 0)) return 0;
    if (!cur_u16(&c, &num_modes)) return 0;
    if (!cur_u32(&c, &active_mode)) return 0;

    char active_name[64] = {0};
    uint8_t mode_r = 0, mode_g = 0, mode_b = 0;
    int got_mode_color = 0;

    for (uint16_t m = 0; m < num_modes; m++) {
        char mname[64] = {0};
        if (!cur_str(&c, mname, sizeof(mname))) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (proto >= 3) {
            if (!cur_u32(&c, &tmp32)) return 0;
            if (!cur_u32(&c, &tmp32)) return 0;
        }
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        if (proto >= 3) {
            if (!cur_u32(&c, &tmp32)) return 0;
        }
        if (!cur_u32(&c, &tmp32)) return 0;
        if (!cur_u32(&c, &tmp32)) return 0;
        uint16_t ncols = 0;
        if (!cur_u16(&c, &ncols)) return 0;
        for (uint16_t k = 0; k < ncols; k++) {
            uint32_t col = 0;
            if (!cur_u32(&c, &col)) return 0;
            if (m == active_mode && !got_mode_color) {
                uint8_t r = col & 0xFF, g = (col >> 8) & 0xFF, b = (col >> 16) & 0xFF;
                if (r || g || b) {
                    mode_r = r; mode_g = g; mode_b = b;
                    got_mode_color = 1;
                }
            }
        }
        if (m == active_mode) snprintf(active_name, sizeof(active_name), "%s", mname);
    }

    uint16_t num_zones = 0;
    if (cur_u16(&c, &num_zones)) {
        int ok = 1;
        for (uint16_t z = 0; z < num_zones && ok; z++) {
            if (!cur_str(&c, NULL, 0) || !cur_skip(&c, 16)) { ok = 0; break; }
            uint16_t mat_len = 0;
            if (!cur_u16(&c, &mat_len) || !cur_skip(&c, mat_len)) { ok = 0; break; }
            if (proto >= 4) {
                uint16_t nseg = 0;
                if (!cur_u16(&c, &nseg)) { ok = 0; break; }
                for (uint16_t sg = 0; sg < nseg; sg++) {
                    if (!cur_str(&c, NULL, 0) || !cur_skip(&c, 12)) { ok = 0; break; }
                }
            }
        }
        uint16_t num_leds = 0;
        if (ok && cur_u16(&c, &num_leds)) {
            for (uint16_t l = 0; l < num_leds && ok; l++) {
                if (!cur_str(&c, NULL, 0) || !cur_skip(&c, 4)) ok = 0;
            }
        }
        uint16_t num_colors = 0;
        if (ok && !got_mode_color && cur_u16(&c, &num_colors)) {
            for (uint16_t l = 0; l < num_colors; l++) {
                uint32_t col = 0;
                if (!cur_u32(&c, &col)) break;
                uint8_t r = col & 0xFF, g = (col >> 8) & 0xFF, b = (col >> 16) & 0xFF;
                if (r || g || b) { mode_r = r; mode_g = g; mode_b = b; got_mode_color = 1; break; }
            }
        }
    }

    uint8_t mode = RGB_SYNC_STATIC;
    if (contains_icase(active_name, "rainbow") || contains_icase(active_name, "spectrum") ||
        contains_icase(active_name, "wave") || contains_icase(active_name, "cycle")) {
        mode = RGB_SYNC_RAINBOW;
    } else if (contains_icase(active_name, "breath") || contains_icase(active_name, "pulse")) {
        mode = RGB_SYNC_BREATHING;
    } else if (contains_icase(active_name, "off") || !got_mode_color) {
        mode = RGB_SYNC_OFF;
    }

    *out_mode = mode; *out_r = mode_r; *out_g = mode_g; *out_b = mode_b;
    return 1;
}

static void *openrgb_sync_thread(void *arg) {
    (void)arg;
    while (running) {
        int fd = socket(AF_INET, SOCK_STREAM, 0);
        if (fd < 0) { sleep(3); continue; }
        struct timeval tv = { .tv_sec = 2, .tv_usec = 0 };
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        struct sockaddr_in addr;
        memset(&addr, 0, sizeof(addr));
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = htons(OPENRGB_PORT);

        if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
            close(fd);
            broadcast_rgb_state(RGB_SYNC_UNAVAIL, 0, 0, 0, 0);
            sleep(3);
            continue;
        }

        uint32_t req_ver = OPENRGB_PROTO_VER, proto = 3;
        if (orgb_send(fd, 0, ORGB_PKT_REQ_PROTO_VER, &req_ver, 4)) {
            uint8_t *resp = NULL; uint32_t rlen = 0;
            if (orgb_recv(fd, &resp, &rlen) && rlen >= 4) {
                uint32_t srv_ver = (uint32_t)resp[0] | ((uint32_t)resp[1] << 8) |
                                   ((uint32_t)resp[2] << 16) | ((uint32_t)resp[3] << 24);
                proto = srv_ver < OPENRGB_PROTO_VER ? srv_ver : OPENRGB_PROTO_VER;
            }
            free(resp);
        }
        const char cname[] = "TabPad";
        orgb_send(fd, 0, ORGB_PKT_SET_CLIENT_NAME, cname, sizeof(cname));
        printf("[tabpad] OpenRGB SDK connected (proto v%u)\n", proto);
        fflush(stdout);

        while (running) {
            if (!orgb_send(fd, 0, ORGB_PKT_REQ_COUNT, NULL, 0)) break;
            uint8_t *cnt_buf = NULL; uint32_t cnt_len = 0;
            if (!orgb_recv(fd, &cnt_buf, &cnt_len) || cnt_len < 4) { free(cnt_buf); break; }
            uint32_t count = (uint32_t)cnt_buf[0] | ((uint32_t)cnt_buf[1] << 8) |
                             ((uint32_t)cnt_buf[2] << 16) | ((uint32_t)cnt_buf[3] << 24);
            free(cnt_buf);

            uint8_t best_mode = RGB_SYNC_OFF, best_r = 0, best_g = 0, best_b = 0;
            int found = 0;
            for (uint32_t i = 0; i < count && i < 16; i++) {
                if (!orgb_send(fd, i, ORGB_PKT_REQ_DATA, &proto, 4)) { found = -1; break; }
                uint8_t *dbuf = NULL; uint32_t dlen = 0;
                if (!orgb_recv(fd, &dbuf, &dlen)) { free(dbuf); found = -1; break; }
                uint8_t m = 0, r = 0, g = 0, b = 0;
                if (dbuf && parse_orgb_controller(dbuf, dlen, proto, &m, &r, &g, &b)) {
                    if (!found || (best_mode == RGB_SYNC_OFF && m != RGB_SYNC_OFF)) {
                        best_mode = m; best_r = r; best_g = g; best_b = b; found = 1;
                    }
                }
                free(dbuf);
            }
            if (found < 0) break;
            if (found > 0) broadcast_rgb_state(best_mode, best_r, best_g, best_b, 0);
            usleep(1200000);
        }

        close(fd);
        broadcast_rgb_state(RGB_SYNC_UNAVAIL, 0, 0, 0, 0);
        sleep(2);
    }
    return NULL;
}

/* ---------- uinput helpers ---------- */
typedef struct {
    struct input_event evs[MAX_BATCH_EVENTS];
    int n;
} EventBatch;

static inline void batch_push(EventBatch *b, uint16_t type, uint16_t code, int32_t val) {
    if (b->n >= MAX_BATCH_EVENTS) return;
    struct input_event *ie = &b->evs[b->n++];
    ie->time.tv_sec = 0;
    ie->time.tv_usec = 0;
    ie->type = type;
    ie->code = code;
    ie->value = val;
}

static inline void batch_flush(int fd, EventBatch *b) {
    if (b->n <= 0) return;
    ssize_t unused = write(fd, b->evs, (size_t)b->n * sizeof(struct input_event));
    (void)unused;
    b->n = 0;
}

static void setup_abs(int fd, uint16_t code, int32_t min_v, int32_t max_v, int32_t res) {
    struct uinput_abs_setup abs_setup;
    memset(&abs_setup, 0, sizeof(abs_setup));
    abs_setup.code = code;
    abs_setup.absinfo.minimum = min_v;
    abs_setup.absinfo.maximum = max_v;
    abs_setup.absinfo.resolution = res;
    if (ioctl(fd, UI_ABS_SETUP, &abs_setup) < 0) {
        perror("UI_ABS_SETUP");
        exit(1);
    }
}

static int wait_for_uinput(void) {
    int warned = 0;
    while (running) {
        int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
        if (fd >= 0) {
            close(fd);
            return 0;
        }
        if (!warned) {
            fprintf(stderr,
                    "[tabpad] waiting for /dev/uinput access (%s); "
                    "will retry automatically...\n",
                    strerror(errno));
            fflush(stderr);
            warned = 1;
        }
        sleep(2);
    }
    return -1;
}

static int create_touchpad(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) { perror("open /dev/uinput (touchpad)"); return -1; }

    ioctl(fd, UI_SET_EVBIT, EV_SYN);
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);

    ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(fd, UI_SET_KEYBIT, BTN_LEFT);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOOL_FINGER);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOOL_DOUBLETAP);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOOL_TRIPLETAP);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOOL_QUADTAP);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOOL_QUINTTAP);

    ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_POINTER);
    ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_BUTTONPAD);

    setup_abs(fd, ABS_X, 0, MAX_X, RES_UNITS_PER_MM);
    setup_abs(fd, ABS_Y, 0, MAX_Y, RES_UNITS_PER_MM);
    setup_abs(fd, ABS_MT_SLOT, 0, MAX_SLOTS - 1, 0);
    setup_abs(fd, ABS_MT_TRACKING_ID, 0, 65535, 0);
    setup_abs(fd, ABS_MT_POSITION_X, 0, MAX_X, RES_UNITS_PER_MM);
    setup_abs(fd, ABS_MT_POSITION_Y, 0, MAX_Y, RES_UNITS_PER_MM);

    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id.bustype = BUS_USB;
    usetup.id.vendor = 0x1209;
    usetup.id.product = 0x7a01;
    usetup.id.version = 1;
    snprintf(usetup.name, UINPUT_MAX_NAME_SIZE, "TabPad Multitouch Touchpad");

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        perror("UI_DEV_CREATE");
        close(fd);
        return -1;
    }
    return fd;
}

static int create_media_keys(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) { perror("open /dev/uinput (media)"); return -1; }

    ioctl(fd, UI_SET_EVBIT, EV_SYN);
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_KEYBIT, KEY_VOLUMEUP);
    ioctl(fd, UI_SET_KEYBIT, KEY_VOLUMEDOWN);
    ioctl(fd, UI_SET_KEYBIT, KEY_MUTE);

    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id.bustype = BUS_USB;
    usetup.id.vendor = 0x1209;
    usetup.id.product = 0x7a02;
    usetup.id.version = 1;
    snprintf(usetup.name, UINPUT_MAX_NAME_SIZE, "TabPad Media Keys");

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        perror("UI_DEV_CREATE media");
        close(fd);
        return -1;
    }
    return fd;
}

static void emit_media_key(int mfd, uint8_t action) {
    if (mfd < 0) return;
    uint16_t key = 0;
    if (action == MEDIA_VOL_UP) key = KEY_VOLUMEUP;
    else if (action == MEDIA_VOL_DOWN) key = KEY_VOLUMEDOWN;
    else if (action == MEDIA_MUTE) key = KEY_MUTE;
    else return;

    pthread_mutex_lock(&uinput_mtx);
    EventBatch b = { .n = 0 };
    batch_push(&b, EV_KEY, key, 1);
    batch_push(&b, EV_SYN, SYN_REPORT, 0);
    batch_push(&b, EV_KEY, key, 0);
    batch_push(&b, EV_SYN, SYN_REPORT, 0);
    batch_flush(mfd, &b);
    pthread_mutex_unlock(&uinput_mtx);
}

typedef struct {
    int32_t id;
    uint16_t x;
    uint16_t y;
} __attribute__((packed)) WirePointer;

typedef struct {
    int slot_id[MAX_SLOTS];
    int32_t last_x[MAX_SLOTS];
    int32_t last_y[MAX_SLOTS];
    int prev_active;
    int prev_btn_left;
} TouchState;

static void reset_touch_state(int ufd, TouchState *st) {
    pthread_mutex_lock(&uinput_mtx);
    EventBatch b = { .n = 0 };
    int any = 0;
    for (int s = 0; s < MAX_SLOTS; s++) {
        if (st->slot_id[s] != -1) {
            batch_push(&b, EV_ABS, ABS_MT_SLOT, s);
            batch_push(&b, EV_ABS, ABS_MT_TRACKING_ID, -1);
            st->slot_id[s] = -1;
            st->last_x[s] = -1;
            st->last_y[s] = -1;
            any = 1;
        }
    }
    if (any || st->prev_active > 0 || st->prev_btn_left) {
        batch_push(&b, EV_KEY, BTN_TOUCH, 0);
        batch_push(&b, EV_KEY, BTN_LEFT, 0);
        batch_push(&b, EV_KEY, BTN_TOOL_FINGER, 0);
        batch_push(&b, EV_KEY, BTN_TOOL_DOUBLETAP, 0);
        batch_push(&b, EV_KEY, BTN_TOOL_TRIPLETAP, 0);
        batch_push(&b, EV_KEY, BTN_TOOL_QUADTAP, 0);
        batch_push(&b, EV_KEY, BTN_TOOL_QUINTTAP, 0);
        batch_push(&b, EV_SYN, SYN_REPORT, 0);
        batch_flush(ufd, &b);
    }
    st->prev_active = 0;
    st->prev_btn_left = 0;
    pthread_mutex_unlock(&uinput_mtx);
}

static void apply_frame(int ufd, TouchState *st, const WirePointer *ptrs, uint8_t count, uint8_t flags) {
    if (count > MAX_SLOTS) count = MAX_SLOTS;
    pthread_mutex_lock(&uinput_mtx);
    EventBatch b = { .n = 0 };

    for (int s = 0; s < MAX_SLOTS; s++) {
        if (st->slot_id[s] == -1) continue;
        int found = 0;
        for (uint8_t i = 0; i < count; i++) {
            if (ptrs[i].id == st->slot_id[s]) { found = 1; break; }
        }
        if (!found) {
            batch_push(&b, EV_ABS, ABS_MT_SLOT, s);
            batch_push(&b, EV_ABS, ABS_MT_TRACKING_ID, -1);
            st->slot_id[s] = -1;
            st->last_x[s] = -1;
            st->last_y[s] = -1;
        }
    }

    for (uint8_t i = 0; i < count; i++) {
        int32_t pid = ptrs[i].id;
        int32_t x = ptrs[i].x > MAX_X ? MAX_X : ptrs[i].x;
        int32_t y = ptrs[i].y > MAX_Y ? MAX_Y : ptrs[i].y;

        int slot = -1, is_new = 0;
        for (int s = 0; s < MAX_SLOTS; s++) {
            if (st->slot_id[s] == pid) { slot = s; break; }
        }
        if (slot == -1) {
            for (int s = 0; s < MAX_SLOTS; s++) {
                if (st->slot_id[s] == -1) { slot = s; st->slot_id[s] = pid; is_new = 1; break; }
            }
        }
        if (slot == -1) continue;

        if (is_new || st->last_x[slot] != x || st->last_y[slot] != y) {
            batch_push(&b, EV_ABS, ABS_MT_SLOT, slot);
            if (is_new) batch_push(&b, EV_ABS, ABS_MT_TRACKING_ID, pid & 0xFFFF);
            if (is_new || st->last_x[slot] != x) {
                batch_push(&b, EV_ABS, ABS_MT_POSITION_X, x);
                st->last_x[slot] = x;
            }
            if (is_new || st->last_y[slot] != y) {
                batch_push(&b, EV_ABS, ABS_MT_POSITION_Y, y);
                st->last_y[slot] = y;
            }
        }
    }

    if (count > 0) {
        int32_t x0 = ptrs[0].x > MAX_X ? MAX_X : ptrs[0].x;
        int32_t y0 = ptrs[0].y > MAX_Y ? MAX_Y : ptrs[0].y;
        batch_push(&b, EV_ABS, ABS_X, x0);
        batch_push(&b, EV_ABS, ABS_Y, y0);
    }

    if (count != st->prev_active) {
        batch_push(&b, EV_KEY, BTN_TOUCH, count > 0 ? 1 : 0);
        batch_push(&b, EV_KEY, BTN_TOOL_FINGER, count == 1 ? 1 : 0);
        batch_push(&b, EV_KEY, BTN_TOOL_DOUBLETAP, count == 2 ? 1 : 0);
        batch_push(&b, EV_KEY, BTN_TOOL_TRIPLETAP, count == 3 ? 1 : 0);
        batch_push(&b, EV_KEY, BTN_TOOL_QUADTAP, count == 4 ? 1 : 0);
        batch_push(&b, EV_KEY, BTN_TOOL_QUINTTAP, count >= 5 ? 1 : 0);
    }

    int btn_left = (flags & 1) ? 1 : 0;
    if (btn_left != st->prev_btn_left) {
        batch_push(&b, EV_KEY, BTN_LEFT, btn_left);
        st->prev_btn_left = btn_left;
    }

    if (b.n > 0) {
        batch_push(&b, EV_SYN, SYN_REPORT, 0);
        batch_flush(ufd, &b);
    }
    st->prev_active = count;
    pthread_mutex_unlock(&uinput_mtx);
}

/* ---------- Shared client session handler (used by BOTH TCP USB & Bluetooth RFCOMM) ---------- */
typedef struct {
    int fd;
    int is_tcp;
    char label[64];
} ClientArgs;

static void *client_session_thread(void *arg) {
    ClientArgs *ca = (ClientArgs *)arg;
    int cfd = ca->fd;
    int is_tcp = ca->is_tcp;
    char label[64];
    snprintf(label, sizeof(label), "%s", ca->label);
    free(ca);

    int yes = 1;
    if (is_tcp) {
        int tos = IPTOS_LOWDELAY;
        setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes));
        setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
        setsockopt(cfd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
    }

    pthread_mutex_lock(&tx_mtx);
    active_client_fd = cfd;
    pthread_mutex_unlock(&tx_mtx);

    printf("[tabpad] tablet connected (%s)\n", label);
    fflush(stdout);

    TouchState st;
    FrameStats fs = {0};
    for (int i = 0; i < MAX_SLOTS; i++) {
        st.slot_id[i] = -1;
        st.last_x[i] = -1;
        st.last_y[i] = -1;
    }
    st.prev_active = 0;
    st.prev_btn_left = 0;

    uint8_t hdr[4];
    WirePointer ptrs[MAX_SLOTS];
    int sent_initial_rgb = 0;

    while (running) {
        int r = read_exact(cfd, hdr, sizeof(hdr));
        if (r <= 0) break;
        if (hdr[0] != PROTO_MAGIC || hdr[1] != PROTO_VERSION) {
            fprintf(stderr, "[tabpad] bad header (%s): %02x %02x\n", label, hdr[0], hdr[1]);
            break;
        }
        uint8_t count = hdr[2];
        uint8_t flags = hdr[3];
        if (count == PROTO_PING_COUNT) {
            uint8_t pong = PROTO_MAGIC;
            send_client_bytes(cfd, &pong, 1);
            if (!sent_initial_rgb) {
                sent_initial_rgb = 1;
                broadcast_rgb_state(cur_rgb_state[0], cur_rgb_state[1], cur_rgb_state[2], cur_rgb_state[3], 1);
            }
            if (is_tcp) setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
            continue;
        }
        if (count == PROTO_MEDIA_COUNT) {
            emit_media_key(global_mfd, flags);
            if (is_tcp) setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
            continue;
        }
        uint8_t read_count = count > MAX_SLOTS ? MAX_SLOTS : count;
        if (read_count > 0) {
            if (read_exact(cfd, ptrs, read_count * sizeof(WirePointer)) <= 0) break;
        }
        if (count > MAX_SLOTS) {
            WirePointer dummy;
            for (uint8_t k = MAX_SLOTS; k < count; k++) {
                if (read_exact(cfd, &dummy, sizeof(dummy)) <= 0) goto disconnect;
            }
        }
        /* Anti-burst coalescing: if more same-finger-count MOVE frames are already queued in the kernel
           socket buffer (0.00ms burst), drain to the freshest coordinates so libinput never sees dt=0 spikes */
        if (read_count > 0 && read_count == (uint8_t)st.prev_active && flags == 0) {
            uint8_t peek_hdr[4];
            for (int drain = 0; drain < 16; drain++) {
                ssize_t pn = recv(cfd, peek_hdr, 4, MSG_PEEK | MSG_DONTWAIT);
                if (pn < 4) break;
                if (peek_hdr[0] != PROTO_MAGIC || peek_hdr[1] != PROTO_VERSION) break;
                if (peek_hdr[2] != read_count || peek_hdr[3] != 0) break;
                if (read_exact(cfd, hdr, 4) <= 0) goto disconnect;
                if (read_exact(cfd, ptrs, read_count * sizeof(WirePointer)) <= 0) goto disconnect;
            }
        }
        stats_record_frame(&fs, label, read_count);
        apply_frame(global_ufd, &st, ptrs, read_count, flags);
        if (is_tcp) setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
    }

disconnect:
    pthread_mutex_lock(&tx_mtx);
    if (active_client_fd == cfd) active_client_fd = -1;
    pthread_mutex_unlock(&tx_mtx);

    reset_touch_state(global_ufd, &st);
    close(cfd);
    printf("[tabpad] tablet disconnected (%s)\n", label);
    fflush(stdout);
    return NULL;
}

static void spawn_client_session(int fd, int is_tcp, const char *label) {
    ClientArgs *ca = malloc(sizeof(ClientArgs));
    if (!ca) { close(fd); return; }
    ca->fd = fd;
    ca->is_tcp = is_tcp;
    snprintf(ca->label, sizeof(ca->label), "%s", label);
    pthread_t thr;
    if (pthread_create(&thr, NULL, client_session_thread, ca) == 0) {
        pthread_detach(thr);
    } else {
        free(ca);
        close(fd);
    }
}

/* ---------- BlueZ Profile1 (RFCOMM server via sd-bus) ---------- */
static int bt_profile_release(sd_bus_message *m, void *userdata, sd_bus_error *ret_error) {
    (void)userdata; (void)ret_error;
    return sd_bus_reply_method_return(m, "");
}

static int bt_profile_new_connection(sd_bus_message *m, void *userdata, sd_bus_error *ret_error) {
    (void)userdata; (void)ret_error;
    const char *device_path = NULL;
    int fd = -1;
    int r = sd_bus_message_read(m, "oh", &device_path, &fd);
    if (r < 0 || fd < 0) {
        fprintf(stderr, "[tabpad] BT NewConnection read error: %s\n", strerror(-r));
        return sd_bus_reply_method_return(m, "");
    }
    int dup_fd = dup(fd);
    if (dup_fd >= 0) {
        /* Make blocking for our read_exact loop */
        int fl = fcntl(dup_fd, F_GETFL, 0);
        if (fl >= 0) fcntl(dup_fd, F_SETFL, fl & ~O_NONBLOCK);
        char lbl[64];
        snprintf(lbl, sizeof(lbl), "Bluetooth %s", device_path ? device_path : "");
        spawn_client_session(dup_fd, 0, lbl);
    }
    return sd_bus_reply_method_return(m, "");
}

static int bt_profile_request_disconnection(sd_bus_message *m, void *userdata, sd_bus_error *ret_error) {
    (void)userdata; (void)ret_error;
    return sd_bus_reply_method_return(m, "");
}

static const sd_bus_vtable bt_profile_vtable[] = {
    SD_BUS_VTABLE_START(0),
    SD_BUS_METHOD("Release", "", "", bt_profile_release, SD_BUS_VTABLE_UNPRIVILEGED),
    SD_BUS_METHOD("NewConnection", "oha{sv}", "", bt_profile_new_connection, SD_BUS_VTABLE_UNPRIVILEGED),
    SD_BUS_METHOD("RequestDisconnection", "o", "", bt_profile_request_disconnection, SD_BUS_VTABLE_UNPRIVILEGED),
    SD_BUS_VTABLE_END
};

static void *bt_rfcomm_dbus_thread(void *arg) {
    (void)arg;
    sd_bus *bus = NULL;
    sd_bus_slot *slot = NULL;

    int r = sd_bus_open_system(&bus);
    if (r < 0) {
        fprintf(stderr, "[tabpad] sd_bus_open_system failed: %s\n", strerror(-r));
        return NULL;
    }

    r = sd_bus_add_object_vtable(bus, &slot, TABPAD_BT_PROFILE_PATH,
                                 "org.bluez.Profile1", bt_profile_vtable, NULL);
    if (r < 0) {
        fprintf(stderr, "[tabpad] sd_bus_add_object_vtable failed: %s\n", strerror(-r));
        sd_bus_unref(bus);
        return NULL;
    }

    sd_bus_message *call = NULL;
    r = sd_bus_message_new_method_call(bus, &call, "org.bluez", "/org/bluez",
                                       "org.bluez.ProfileManager1", "RegisterProfile");
    if (r >= 0) {
        sd_bus_message_append(call, "os", TABPAD_BT_PROFILE_PATH, TABPAD_BT_UUID);
        sd_bus_message_open_container(call, 'a', "{sv}");
        sd_bus_message_append(call, "{sv}", "Name", "s", "TabPad");
        sd_bus_message_append(call, "{sv}", "Role", "s", "server");
        sd_bus_message_append(call, "{sv}", "Channel", "q", (uint16_t)TABPAD_BT_CHANNEL);
        sd_bus_message_append(call, "{sv}", "RequireAuthentication", "b", 0);
        sd_bus_message_append(call, "{sv}", "RequireAuthorization", "b", 0);
        sd_bus_message_close_container(call);

        sd_bus_error err = SD_BUS_ERROR_NULL;
        r = sd_bus_call(bus, call, 0, &err, NULL);
        sd_bus_message_unref(call);
        if (r < 0) {
            fprintf(stderr, "[tabpad] BlueZ RegisterProfile failed: %s (%s)\n",
                    err.name ? err.name : "", err.message ? err.message : strerror(-r));
            sd_bus_error_free(&err);
            sd_bus_slot_unref(slot);
            sd_bus_unref(bus);
            return NULL;
        }
        sd_bus_error_free(&err);
        printf("[tabpad] Bluetooth RFCOMM Profile1 registered (UUID %s, ch %d)\n",
               TABPAD_BT_UUID, TABPAD_BT_CHANNEL);
        fflush(stdout);
    }

    while (running) {
        r = sd_bus_process(bus, NULL);
        if (r < 0) break;
        if (r > 0) continue;
        sd_bus_wait(bus, 250000); /* 250ms */
    }

    sd_bus_slot_unref(slot);
    sd_bus_unref(bus);
    return NULL;
}

static void *udp_server_thread(void *arg) {
    int uport = *(int *)arg;
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) { perror("udp socket"); return NULL; }

    int yes = 1;
    int tos = IPTOS_LOWDELAY;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
    setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));

    struct timeval tv = { .tv_sec = 1, .tv_usec = 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons((uint16_t)uport);

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("udp bind");
        close(fd);
        return NULL;
    }

    pthread_mutex_lock(&tx_mtx);
    global_udp_fd = fd;
    pthread_mutex_unlock(&tx_mtx);

    char host[64] = "linux";
    gethostname(host, sizeof(host) - 1);
    host[sizeof(host) - 1] = '\0';

    printf("[tabpad] Wi-Fi UDP listener active on 0.0.0.0:%d (host=%s)\n", uport, host);
    fflush(stdout);

    TouchState st;
    FrameStats fs = {0};
    for (int i = 0; i < MAX_SLOTS; i++) {
        st.slot_id[i] = -1;
        st.last_x[i] = -1;
        st.last_y[i] = -1;
    }
    st.prev_active = 0;
    st.prev_btn_left = 0;

    uint8_t buf[256];
    struct sockaddr_in peer;
    socklen_t plen = sizeof(peer);
    int idle_ticks = 0;

    while (running) {
        plen = sizeof(peer);
        ssize_t n = recvfrom(fd, buf, sizeof(buf), 0, (struct sockaddr *)&peer, &plen);
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
                idle_ticks++;
                if (idle_ticks >= 3 && st.prev_active > 0) {
                    reset_touch_state(global_ufd, &st);
                }
                if (idle_ticks >= 5) {
                    pthread_mutex_lock(&tx_mtx);
                    has_udp_peer = 0;
                    pthread_mutex_unlock(&tx_mtx);
                }
                continue;
            }
            continue;
        }
        if (n < 4 || buf[0] != PROTO_MAGIC || buf[1] != PROTO_VERSION) continue;
        idle_ticks = 0;

        uint8_t count = buf[2];
        uint8_t flags = buf[3];

        if (count == PROTO_DISCOVER_COUNT) {
            size_t hlen = strlen(host);
            if (hlen > 60) hlen = 60;
            uint8_t reply[64];
            reply[0] = PROTO_DISCOVER_REPLY;
            reply[1] = PROTO_VERSION;
            reply[2] = (uint8_t)hlen;
            memcpy(reply + 3, host, hlen);
            ssize_t unused = sendto(fd, reply, 3 + hlen, MSG_NOSIGNAL, (struct sockaddr *)&peer, plen);
            (void)unused;
            continue;
        }

        int is_new_peer = 0;
        pthread_mutex_lock(&tx_mtx);
        if (!has_udp_peer || active_udp_peer.sin_addr.s_addr != peer.sin_addr.s_addr ||
            active_udp_peer.sin_port != peer.sin_port) {
            active_udp_peer = peer;
            has_udp_peer = 1;
            is_new_peer = 1;
        }
        pthread_mutex_unlock(&tx_mtx);

        if (is_new_peer) {
            char ipstr[INET_ADDRSTRLEN] = {0};
            inet_ntop(AF_INET, &peer.sin_addr, ipstr, sizeof(ipstr));
            printf("[tabpad] tablet connected (Wi-Fi UDP %s:%u)\n", ipstr, ntohs(peer.sin_port));
            fflush(stdout);
            broadcast_rgb_state(cur_rgb_state[0], cur_rgb_state[1], cur_rgb_state[2], cur_rgb_state[3], 1);
        }

        if (count == PROTO_PING_COUNT) {
            uint8_t pong = PROTO_MAGIC;
            ssize_t unused = sendto(fd, &pong, 1, MSG_NOSIGNAL, (struct sockaddr *)&peer, plen);
            (void)unused;
            continue;
        }

        if (count == PROTO_MEDIA_COUNT) {
            emit_media_key(global_mfd, flags);
            continue;
        }

        uint8_t read_count = count > MAX_SLOTS ? MAX_SLOTS : count;
        if ((size_t)n < 4 + (size_t)read_count * sizeof(WirePointer)) continue;
        WirePointer ptrs[MAX_SLOTS];
        if (read_count > 0) {
            memcpy(ptrs, buf + 4, (size_t)read_count * sizeof(WirePointer));
        }
        if (read_count > 0 && read_count == (uint8_t)st.prev_active && flags == 0) {
            uint8_t pbuf[256];
            for (int drain = 0; drain < 16; drain++) {
                ssize_t pn = recvfrom(fd, pbuf, sizeof(pbuf), MSG_PEEK | MSG_DONTWAIT, NULL, NULL);
                if (pn < 4 || pbuf[0] != PROTO_MAGIC || pbuf[1] != PROTO_VERSION) break;
                if (pbuf[2] != read_count || pbuf[3] != 0) break;
                ssize_t dn = recvfrom(fd, buf, sizeof(buf), MSG_DONTWAIT, NULL, NULL);
                if (dn >= (ssize_t)(4 + read_count * sizeof(WirePointer))) {
                    memcpy(ptrs, buf + 4, (size_t)read_count * sizeof(WirePointer));
                } else break;
            }
        }
        stats_record_frame(&fs, "Wi-Fi UDP", read_count);
        apply_frame(global_ufd, &st, ptrs, read_count, flags);
    }

    reset_touch_state(global_ufd, &st);
    pthread_mutex_lock(&tx_mtx);
    global_udp_fd = -1;
    has_udp_peer = 0;
    pthread_mutex_unlock(&tx_mtx);
    close(fd);
    return NULL;
}

static void *adb_watch_thread(void *arg) {
    int port = *(int *)arg;
    char cmd[256];
    snprintf(cmd, sizeof(cmd),
             "adb wait-for-device >/dev/null 2>&1 && adb reverse tcp:%d tcp:%d >/dev/null 2>&1",
             port, port);
    char wait_disc[] = "adb wait-for-disconnect >/dev/null 2>&1";
    while (running) {
        if (system(cmd) == 0) {
            printf("[tabpad] USB device ready: adb reverse tcp:%d -> tcp:%d active\n", port, port);
            fflush(stdout);
            system(wait_disc);
        }
        sleep(1);
    }
    return NULL;
}

int main(int argc, char **argv) {
    int port = DEFAULT_PORT;
    if (argc >= 2) {
        port = atoi(argv[1]);
        if (port <= 0 || port > 65535) port = DEFAULT_PORT;
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_sig;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0; /* no SA_RESTART so accept()/sleep() wake on SIGTERM */
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
    stats_enabled = (getenv("TABPAD_STATS") != NULL);

    if (wait_for_uinput() < 0) return 0;
    global_ufd = create_touchpad();
    if (global_ufd < 0) return 1;
    global_mfd = create_media_keys();
    printf("[tabpad] created uinput devices: Touchpad (%dx%d @ %d u/mm) + Media Keys\n",
           MAX_X + 1, MAX_Y + 1, RES_UNITS_PER_MM);

    int udp_port = DEFAULT_UDP_PORT;
    pthread_t adb_thr, orgb_thr, bt_thr, udp_thr;
    pthread_create(&adb_thr, NULL, adb_watch_thread, &port);
    pthread_detach(adb_thr);
    pthread_create(&orgb_thr, NULL, openrgb_sync_thread, NULL);
    pthread_detach(orgb_thr);
    pthread_create(&bt_thr, NULL, bt_rfcomm_dbus_thread, NULL);
    pthread_detach(bt_thr);
    pthread_create(&udp_thr, NULL, udp_server_thread, &udp_port);
    pthread_detach(udp_thr);

    int sfd = socket(AF_INET, SOCK_STREAM, 0);
    if (sfd < 0) {
        perror("socket");
        if (global_mfd >= 0) { ioctl(global_mfd, UI_DEV_DESTROY); close(global_mfd); }
        ioctl(global_ufd, UI_DEV_DESTROY);
        close(global_ufd);
        return 1;
    }
    int yes = 1;
    setsockopt(sfd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);

    if (bind(sfd, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(sfd, 4) < 0) {
        perror("bind/listen");
        close(sfd);
        if (global_mfd >= 0) { ioctl(global_mfd, UI_DEV_DESTROY); close(global_mfd); }
        ioctl(global_ufd, UI_DEV_DESTROY);
        close(global_ufd);
        return 1;
    }

    printf("[tabpad] listening on TCP 127.0.0.1:%d + Bluetooth RFCOMM\n", port);
    fflush(stdout);

    while (running) {
        int cfd = accept(sfd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            perror("accept");
            break;
        }
        spawn_client_session(cfd, 1, "USB");
    }

    close(sfd);
    if (global_mfd >= 0) { ioctl(global_mfd, UI_DEV_DESTROY); close(global_mfd); }
    ioctl(global_ufd, UI_DEV_DESTROY);
    close(global_ufd);
    return 0;
}
