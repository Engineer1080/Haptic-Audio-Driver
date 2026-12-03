#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

enum { max_burst_ms = 100, cooldown_ms = 350, max_level = 200 };
static volatile sig_atomic_t stopping;

static void stop_requested(int signal_number)
{
    (void)signal_number;
    stopping = 1;
}

static bool has_feature(const unsigned char *bits, unsigned int feature)
{
    return (bits[feature / 8] & (1u << (feature % 8))) != 0;
}

static int open_evdev(const char *path, bool drive)
{
    int fd = open(path, (drive ? O_RDWR : O_RDONLY) | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        perror(path);
        return -1;
    }
    struct stat status;
    int version;
    if (fstat(fd, &status) < 0 || !S_ISCHR(status.st_mode) ||
        ioctl(fd, EVIOCGVERSION, &version) < 0) {
        fprintf(stderr, "%s is not a Linux evdev device\n", path);
        close(fd);
        return -1;
    }
    return fd;
}

static int probe(const char *path)
{
    int fd = open_evdev(path, false);
    if (fd < 0) return 1;
    unsigned char bits[(FF_CNT + 7) / 8] = {0};
    char name[256] = {0};
    int slots = 0;
    (void)ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
    (void)ioctl(fd, EVIOCGBIT(EV_FF, sizeof(bits)), bits);
    (void)ioctl(fd, EVIOCGEFFECTS, &slots);
    printf("%s (%s): slots=%d rumble=%s periodic-sine=%s\n",
           path, name[0] ? name : "unnamed", slots,
           has_feature(bits, FF_RUMBLE) ? "yes" : "no",
           has_feature(bits, FF_PERIODIC) && has_feature(bits, FF_SINE) ? "yes" : "no");
    close(fd);
    return 0;
}

static int set_playing(int fd, int id, int value)
{
    struct input_event event = { .type = EV_FF, .code = (uint16_t)id, .value = value };
    return write(fd, &event, sizeof(event)) == (ssize_t)sizeof(event) ? 0 : -1;
}

static int64_t monotonic_ms(void)
{
    struct timespec time;
    if (clock_gettime(CLOCK_MONOTONIC, &time) != 0) return -1;
    return (int64_t)time.tv_sec * 1000 + time.tv_nsec / 1000000;
}

static int run(const char *path, bool sine)
{
    int fd = open_evdev(path, true);
    if (fd < 0) return 1;
    unsigned char bits[(FF_CNT + 7) / 8] = {0};
    int slots = 0;
    if (ioctl(fd, EVIOCGBIT(EV_FF, sizeof(bits)), bits) < 0 ||
        ioctl(fd, EVIOCGEFFECTS, &slots) < 0 || slots <= 0 ||
        (sine ? (!has_feature(bits, FF_PERIODIC) || !has_feature(bits, FF_SINE))
              : !has_feature(bits, FF_RUMBLE))) {
        fprintf(stderr, "%s does not support the requested force-feedback effect\n", path);
        close(fd);
        return 1;
    }
    if (flock(fd, LOCK_EX | LOCK_NB) < 0) {
        perror("Locking the HAD actuator");
        close(fd);
        return 1;
    }
    struct sigaction action = { .sa_handler = stop_requested };
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGTERM, &action, NULL) < 0 || sigaction(SIGINT, &action, NULL) < 0) {
        perror("Installing signal handlers");
        close(fd);
        return 1;
    }
    setvbuf(stdout, NULL, _IOLBF, 0);
    puts("ready");
    struct ff_effect effect = { .id = -1 };
    int result = 0;
    int64_t next_start = 0;
    char line[80];
    while (!stopping && fgets(line, sizeof(line), stdin)) {
        int duration, strength, period;
        char extra;
        if (stopping) break;
        if (!strchr(line, '\n') || sscanf(line, "%5d %5d %5d %c", &duration, &strength, &period, &extra) != 3 ||
            duration < 1 || duration > max_burst_ms || strength < 1 || strength > max_level ||
            (sine ? period < 4 || period > 20 : period != 0)) {
            fputs("Invalid HAD actuator command\n", stderr);
            result = 1;
            break;
        }
        int64_t now = monotonic_ms();
        if (now < 0) {
            perror("Reading monotonic time");
            result = 1;
            break;
        }
        if (now < next_start) {
            puts("cooling");
            continue;
        }
        effect.type = sine ? FF_PERIODIC : FF_RUMBLE;
        effect.replay.length = (uint16_t)duration;
        if (sine) {
            effect.u.periodic.waveform = FF_SINE;
            effect.u.periodic.period = (uint16_t)period;
            effect.u.periodic.magnitude = (int16_t)(strength * INT16_MAX / 1000);
            effect.u.periodic.envelope.attack_length = 8;
            effect.u.periodic.envelope.fade_length = 8;
        } else {
            effect.u.rumble.strong_magnitude = (uint16_t)(strength * UINT16_MAX / 1000);
        }
        if (ioctl(fd, EVIOCSFF, &effect) < 0 || set_playing(fd, effect.id, 1) < 0) {
            perror("Submitting a force-feedback effect");
            result = 1;
            break;
        }
        next_start = monotonic_ms() + duration + cooldown_ms;
        puts("played");
    }
    if (effect.id >= 0) {
        (void)set_playing(fd, effect.id, 0);
        (void)ioctl(fd, EVIOCRMFF, effect.id);
    }
    close(fd);
    return result;
}

int main(int argc, char **argv)
{
    if (argc == 3 && strcmp(argv[1], "probe") == 0) return probe(argv[2]);
    if (argc == 4 && strcmp(argv[1], "run") == 0) {
        if (strcmp(argv[3], "rumble") == 0) return run(argv[2], false);
        if (strcmp(argv[3], "sine") == 0) return run(argv[2], true);
    }
    fputs("Usage: had-evdev probe DEVICE | had-evdev run DEVICE rumble|sine\n", stderr);
    return 2;
}
