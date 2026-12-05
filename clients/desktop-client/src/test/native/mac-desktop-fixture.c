/* Test-only macOS interposition for the forked JVM. The application still uses
 * its normal JDK HTTPS client and SecKeychainCopyDefault. */
#include <Security/Security.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define FIXTURE_PORT 49193

static int fixture_connect(int fd, const struct sockaddr *address, socklen_t length) {
    const char *path = getenv("LIFEOS_FIXTURE_SOCKET");
    in_port_t port;
    if (address->sa_family == AF_INET) {
        port = ((const struct sockaddr_in *)address)->sin_port;
    } else if (address->sa_family == AF_INET6) {
        port = ((const struct sockaddr_in6 *)address)->sin6_port;
    } else {
        return connect(fd, address, length);
    }

    /* Even a misconfigured test client must never reach an existing TCP server. */
    if (!path || ntohs(port) != FIXTURE_PORT) {
        errno = ECONNREFUSED;
        return -1;
    }
    struct sockaddr_un target = { .sun_family = AF_UNIX };
    size_t path_length = strlen(path);
    if (path_length >= sizeof(target.sun_path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    memcpy(target.sun_path, path, path_length + 1);
    target.sun_len = SUN_LEN(&target);
    int replacement = socket(AF_UNIX, SOCK_STREAM, 0);
    if (replacement < 0) return -1;
    int fd_flags = fcntl(fd, F_GETFD);
    int status = fcntl(fd, F_GETFL);
    if (fd_flags < 0 || status < 0 || fcntl(replacement, F_SETFL, status) < 0
            || dup2(replacement, fd) < 0 || fcntl(fd, F_SETFD, fd_flags) < 0) {
        int error = errno;
        close(replacement);
        errno = error;
        return -1;
    }
    close(replacement);
    return connect(fd, (const struct sockaddr *)&target, target.sun_len);
}

static int fixture_getsockname(int fd, struct sockaddr *address, socklen_t *length) {
    socklen_t capacity = *length;
    int result = getsockname(fd, address, length);
    if (result != 0 || address->sa_family != AF_UNIX || capacity < sizeof(struct sockaddr_in6)) return result;

    /* SocketChannel still queries the local address using its internet family. */
    const char *path = getenv("LIFEOS_FIXTURE_SOCKET");
    struct sockaddr_un peer = {0};
    socklen_t peer_length = sizeof(peer);
    if (path && getpeername(fd, (struct sockaddr *)&peer, &peer_length) == 0
            && peer.sun_family == AF_UNIX && strncmp(path, peer.sun_path, sizeof(peer.sun_path)) == 0) {
        struct sockaddr_in6 local = {
            .sin6_len = sizeof(local), .sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT
        };
        memcpy(address, &local, sizeof(local));
        *length = sizeof(local);
    }
    return result;
}

static OSStatus fixture_keychain(SecKeychainRef *keychain) {
    const char *path = getenv("LIFEOS_FIXTURE_KEYCHAIN");
    return path ? SecKeychainOpen(path, keychain) : errSecNoDefaultKeychain;
}

static OSStatus fixture_keychain_delete(SecKeychainItemRef item) {
    const char *fail = getenv("LIFEOS_FIXTURE_FAIL_DELETE");
    return fail && strcmp(fail, "1") == 0 ? errSecInteractionNotAllowed : SecKeychainItemDelete(item);
}

/* The probe checks the symbol before it starts JavaFX or accesses Keychain. */
int lifeos_desktop_fixture_loaded(void) { return 1; }

#define INTERPOSE(replacement, original) \
    __attribute__((used, section("__DATA,__interpose"))) \
    static const struct { const void *replacement; const void *original; } pair_##original = { \
        (const void *)&replacement, (const void *)&original \
    }

INTERPOSE(fixture_connect, connect);
INTERPOSE(fixture_getsockname, getsockname);
INTERPOSE(fixture_keychain, SecKeychainCopyDefault);
INTERPOSE(fixture_keychain_delete, SecKeychainItemDelete);
