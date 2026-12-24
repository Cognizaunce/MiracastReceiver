/*
 * wfdctl — wpa_supplicant control client, injects the WFD IE for a Wi-Fi Display sink.
 *
 * Why: Windows finds wireless displays by the WFD IE in beacons/probe responses,
 * which only wpa_supplicant can broadcast. WifiP2pManager.setWFDInfo() needs
 * the signature permission CONFIGURE_WIFI_DISPLAY,
 * so apps get a SecurityException (seen in logs:
 * "Wifi Display Permission denied for uid = 10392").
 *
 * Workaround: talk to wpa_supplicant's control socket directly. It is owned by wifi
 * and guarded by SELinux, so su must launch this. ROMs rarely ship wpa_cli.
 *
 * Packaging: named libwfdctl.so so AGP puts it in jniLibs and extracts it
 * to nativeLibraryDir with execute permission.
 *
 * Protocol: UNIX datagram socket, plain text. The client socket must be in a directory
 * wpa_supplicant can write to (inherits the wifi_data_file label), chowned to wifi.
 *
 * Usage: libwfdctl.so <ctrl_socket> <command> [command...]
 * Example: libwfdctl.so /data/misc/wifi/sockets/p2p0 "SET wifi_display 1" \
 *                   "WFD_SUBELEM_SET 0 000600111c440032"
 */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define WIFI_UID 1010 /* AID_WIFI */

static int ctrl_fd = -1;
static char local_path[108];
static char last_reply[4096];
static int received_reply;

static int ctrl_open(const char *server_path)
{
    struct sockaddr_un local, dest;
    char dir[108];
    char *dir_end;

    ctrl_fd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (ctrl_fd < 0) {
        fprintf(stderr, "socket() failed: %s\n", strerror(errno));
        return -1;
    }

    snprintf(dir, sizeof(dir), "%s", server_path);
    dir_end = strrchr(dir, '/');
    if (dir_end)
        *dir_end = '\0';
    snprintf(local_path, sizeof(local_path), "%s/wfdctl_%d", dir, (int) getpid());

    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    snprintf(local.sun_path, sizeof(local.sun_path), "%s", local_path);
    unlink(local_path);
    if (bind(ctrl_fd, (struct sockaddr *) &local, sizeof(local)) < 0) {
        fprintf(stderr, "bind(%s) failed: %s\n", local_path, strerror(errno));
        return -1;
    }
    /* wpa_supplicant runs as wifi and must be able to reply */
    if (chown(local_path, WIFI_UID, WIFI_UID) < 0)
        fprintf(stderr, "warn: chown failed: %s\n", strerror(errno));
    if (chmod(local_path, 0770) < 0)
        fprintf(stderr, "warn: chmod failed: %s\n", strerror(errno));

    memset(&dest, 0, sizeof(dest));
    dest.sun_family = AF_UNIX;
    snprintf(dest.sun_path, sizeof(dest.sun_path), "%s", server_path);
    if (connect(ctrl_fd, (struct sockaddr *) &dest, sizeof(dest)) < 0) {
        fprintf(stderr, "connect(%s) failed: %s\n", server_path, strerror(errno));
        return -1;
    }
    return 0;
}

/*
 * Sends one command and tries to read the reply.
 * With SELinux enforcing the reply is denied (scontext=su),
 * but the command still runs: WFD_SUBELEM_GET returns the new value.
 * So a missing reply is logged, not a failure.
 */
static int ctrl_request(const char *cmd)
{
    char reply[4096];
    struct timeval tv;
    ssize_t n;
    last_reply[0] = '\0';
    received_reply = 0;

    if (send(ctrl_fd, cmd, strlen(cmd), 0) < 0) {
        fprintf(stderr, "send(%s) failed: %s\n", cmd, strerror(errno));
        return -1;
    }

    tv.tv_sec = 2;
    tv.tv_usec = 0;
    setsockopt(ctrl_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    n = recv(ctrl_fd, reply, sizeof(reply) - 1, 0);
    if (n >= 0) {
        reply[n] = '\0';
        received_reply = 1;
        snprintf(last_reply, sizeof(last_reply), "%s", reply);
        last_reply[strcspn(last_reply, "\r\n")] = '\0';
        printf("%s -> %s\n", cmd, reply);
        /* An explicit rejection is different from an SELinux-blocked reply. */
        if (strncmp(reply, "FAIL", 4) == 0 || strncmp(reply, "UNKNOWN COMMAND", 15) == 0)
            return -1;
    } else {
        /* Reply blocked by SELinux; the command usually worked */
        printf("%s -> (sent, no reply)\n", cmd);
    }
    return 0;
}

/* Local helper command: never trust wifi_display_on as evidence of a sink IE.
 * A blocked/unsupported GET still permits the idempotent SET. A readable but
 * different IE after SET is an actual failure, not successful advertising. */
static int ensure_sink(const char *hex)
{
    char command[128];
    ctrl_request("WFD_SUBELEM_GET 0");
    if (strcmp(last_reply, hex) == 0)
        return 0;
    snprintf(command, sizeof(command), "WFD_SUBELEM_SET 0 %s", hex);
    if (ctrl_request(command) < 0)
        return -1;
    if (ctrl_request("WFD_SUBELEM_GET 0") == 0 && received_reply &&
        strcmp(last_reply, hex) != 0) {
        fprintf(stderr, "WFD sink IE readback mismatch\n");
        return -1;
    }
    return 0;
}

int main(int argc, char *argv[])
{
    int i, rc = 0;

    if (argc < 3) {
        fprintf(stderr, "usage: %s <ctrl_socket> <command> [command...]\n", argv[0]);
        return 2;
    }

    if (ctrl_open(argv[1]) < 0) {
        if (local_path[0])
            unlink(local_path);
        return 1;
    }

    for (i = 2; i < argc; i++) {
        int result = strncmp(argv[i], "ENSURE_SINK ", 12) == 0
            ? ensure_sink(argv[i] + 12) : ctrl_request(argv[i]);
        if (result < 0)
            rc = 1;
    }

    if (ctrl_fd >= 0)
        close(ctrl_fd);
    if (local_path[0])
        unlink(local_path);
    return rc;
}
