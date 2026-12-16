#define _GNU_SOURCE
#include <arpa/inet.h>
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
#include <unistd.h>

#define MAX_SLOTS 10
#define MAX_X 4095
#define MAX_Y 2559
#define RES_UNITS_PER_MM 26  /* ~157mm x 98mm virtual touchpad */
#define DEFAULT_PORT 6969
#define PROTO_MAGIC 0x54
#define PROTO_VERSION 1
#define PROTO_MEDIA_COUNT 0xFE
#define PROTO_PING_COUNT 0xFF
#define MEDIA_VOL_UP 1
#define MEDIA_VOL_DOWN 2
#define MEDIA_MUTE 3
#define MAX_BATCH_EVENTS 96

static volatile sig_atomic_t running = 1;

static void handle_sig(int sig) {
    (void)sig;
    running = 0;
}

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

static int create_touchpad(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        perror("open /dev/uinput (touchpad)");
        return -1;
    }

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

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0) {
        perror("UI_DEV_SETUP");
        close(fd);
        return -1;
    }
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        perror("UI_DEV_CREATE");
        close(fd);
        return -1;
    }
    return fd;
}

static int create_media_keys(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        perror("open /dev/uinput (media)");
        return -1;
    }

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

    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0) {
        perror("UI_DEV_SETUP media");
        close(fd);
        return -1;
    }
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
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

    EventBatch b = { .n = 0 };
    batch_push(&b, EV_KEY, key, 1);
    batch_push(&b, EV_SYN, SYN_REPORT, 0);
    batch_push(&b, EV_KEY, key, 0);
    batch_push(&b, EV_SYN, SYN_REPORT, 0);
    batch_flush(mfd, &b);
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
}

static void apply_frame(int ufd, TouchState *st, const WirePointer *ptrs, uint8_t count, uint8_t flags) {
    if (count > MAX_SLOTS) count = MAX_SLOTS;
    EventBatch b = { .n = 0 };

    for (int s = 0; s < MAX_SLOTS; s++) {
        if (st->slot_id[s] == -1) continue;
        int found = 0;
        for (uint8_t i = 0; i < count; i++) {
            if (ptrs[i].id == st->slot_id[s]) {
                found = 1;
                break;
            }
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

        int slot = -1;
        int is_new = 0;
        for (int s = 0; s < MAX_SLOTS; s++) {
            if (st->slot_id[s] == pid) {
                slot = s;
                break;
            }
        }
        if (slot == -1) {
            for (int s = 0; s < MAX_SLOTS; s++) {
                if (st->slot_id[s] == -1) {
                    slot = s;
                    st->slot_id[s] = pid;
                    is_new = 1;
                    break;
                }
            }
        }
        if (slot == -1) continue;

        if (is_new || st->last_x[slot] != x || st->last_y[slot] != y) {
            batch_push(&b, EV_ABS, ABS_MT_SLOT, slot);
            if (is_new) {
                batch_push(&b, EV_ABS, ABS_MT_TRACKING_ID, pid & 0xFFFF);
            }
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

    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, SIG_IGN);

    int ufd = create_touchpad();
    if (ufd < 0) return 1;
    int mfd = create_media_keys();
    printf("[tabpad] created uinput devices: Touchpad (%dx%d @ %d u/mm) + Media Keys\n",
           MAX_X + 1, MAX_Y + 1, RES_UNITS_PER_MM);

    pthread_t adb_thr;
    pthread_create(&adb_thr, NULL, adb_watch_thread, &port);
    pthread_detach(adb_thr);

    int sfd = socket(AF_INET, SOCK_STREAM, 0);
    if (sfd < 0) {
        perror("socket");
        if (mfd >= 0) { ioctl(mfd, UI_DEV_DESTROY); close(mfd); }
        ioctl(ufd, UI_DEV_DESTROY);
        close(ufd);
        return 1;
    }
    int yes = 1;
    setsockopt(sfd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);

    if (bind(sfd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        close(sfd);
        if (mfd >= 0) { ioctl(mfd, UI_DEV_DESTROY); close(mfd); }
        ioctl(ufd, UI_DEV_DESTROY);
        close(ufd);
        return 1;
    }
    if (listen(sfd, 4) < 0) {
        perror("listen");
        close(sfd);
        if (mfd >= 0) { ioctl(mfd, UI_DEV_DESTROY); close(mfd); }
        ioctl(ufd, UI_DEV_DESTROY);
        close(ufd);
        return 1;
    }

    printf("[tabpad] listening on 127.0.0.1:%d (low-latency batched uinput + media)\n", port);
    fflush(stdout);

    TouchState st;
    for (int i = 0; i < MAX_SLOTS; i++) {
        st.slot_id[i] = -1;
        st.last_x[i] = -1;
        st.last_y[i] = -1;
    }
    st.prev_active = 0;
    st.prev_btn_left = 0;

    while (running) {
        int cfd = accept(sfd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            perror("accept");
            break;
        }
        int tos = IPTOS_LOWDELAY;
        setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes));
        setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
        setsockopt(cfd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
        printf("[tabpad] tablet connected\n");
        fflush(stdout);

        uint8_t hdr[4];
        WirePointer ptrs[MAX_SLOTS];
        while (running) {
            int r = read_exact(cfd, hdr, sizeof(hdr));
            if (r <= 0) break;
            if (hdr[0] != PROTO_MAGIC || hdr[1] != PROTO_VERSION) {
                fprintf(stderr, "[tabpad] bad header: %02x %02x\n", hdr[0], hdr[1]);
                break;
            }
            uint8_t count = hdr[2];
            uint8_t flags = hdr[3];
            if (count == PROTO_PING_COUNT) {
                uint8_t pong = PROTO_MAGIC;
                ssize_t unused = send(cfd, &pong, 1, MSG_NOSIGNAL);
                (void)unused;
                setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
                continue;
            }
            if (count == PROTO_MEDIA_COUNT) {
                emit_media_key(mfd, flags);
                setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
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
            apply_frame(ufd, &st, ptrs, read_count, flags);
            setsockopt(cfd, IPPROTO_TCP, TCP_QUICKACK, &yes, sizeof(yes));
        }
disconnect:
        reset_touch_state(ufd, &st);
        close(cfd);
        printf("[tabpad] tablet disconnected\n");
        fflush(stdout);
    }

    close(sfd);
    if (mfd >= 0) { ioctl(mfd, UI_DEV_DESTROY); close(mfd); }
    ioctl(ufd, UI_DEV_DESTROY);
    close(ufd);
    return 0;
}
