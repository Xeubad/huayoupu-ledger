// 使用指定本机 login.keychain-db 的文件型接口。仅通过匿名管道传递口令。
#include <Security/Security.h>
#include <stdio.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

static const char service[] = "asia.xeu.shizhang.stable-manifest.p256";
static const char account[] = "local-backup-v1";
static const size_t secret_size = 64;

static void clear_secret(void *memory, size_t length) {
    volatile unsigned char *bytes = memory;
    while (length-- > 0) *bytes++ = 0;
}

static int pipe_endpoint(int fd) {
    struct stat info;
    return fstat(fd, &info) == 0 && S_ISFIFO(info.st_mode);
}

static int valid_secret(const unsigned char *bytes, size_t len) {
    if (len != secret_size) return 0;
    for (size_t i = 0; i < len; ++i) {
        if (!((bytes[i] >= '0' && bytes[i] <= '9') || (bytes[i] >= 'a' && bytes[i] <= 'f'))) return 0;
    }
    return 1;
}

int main(int argc, char **argv) {
    struct rlimit core = {0, 0};
    if (argc != 3 || setrlimit(RLIMIT_CORE, &core) != 0) return 2;
    if (argv[2][0] != '/' || SecKeychainSetUserInteractionAllowed(false) != errSecSuccess) return 2;
    SecKeychainRef chain = NULL;
    OSStatus status = SecKeychainOpen(argv[2], &chain);
    if (status != errSecSuccess) {
        fprintf(stderr, "本机 Keychain 无法打开（%d）\n", (int)status);
        return 2;
    }
    SecKeychainStatus flags;
    status = SecKeychainGetStatus(chain, &flags);
    if (status != errSecSuccess || !(flags & kSecUnlockStateStatus) || !(flags & kSecReadPermStatus)) {
        CFRelease(chain);
        return 2;
    }
    int result = 2;
    if (strcmp(argv[1], "absent") == 0) {
        status = SecKeychainFindGenericPassword(chain, sizeof(service) - 1, service,
                                               sizeof(account) - 1, account, NULL, NULL, NULL);
        result = status == errSecItemNotFound && (flags & kSecWritePermStatus) ? 0 : 2;
    } else if (strcmp(argv[1], "add") == 0 && pipe_endpoint(STDIN_FILENO)) {
        unsigned char bytes[65] = {0};
        size_t got = fread(bytes, 1, sizeof(bytes), stdin);
        if (!ferror(stdin) && valid_secret(bytes, got)) {
            // Add 不更新已存在的同名条目。文件型 Keychain 从不使用 iCloud 同步条目。
            status = SecKeychainAddGenericPassword(chain, sizeof(service) - 1, service,
                                                  sizeof(account) - 1, account, (UInt32)got, bytes, NULL);
            if (status == errSecSuccess) result = 0;
        }
        clear_secret(bytes, sizeof(bytes));
    } else if (strcmp(argv[1], "get") == 0 && pipe_endpoint(STDOUT_FILENO)) {
        UInt32 length = 0;
        void *data = NULL;
        status = SecKeychainFindGenericPassword(chain, sizeof(service) - 1, service,
                                               sizeof(account) - 1, account, &length, &data, NULL);
        if (status == errSecSuccess && data) {
            if (valid_secret(data, length) && fwrite(data, 1, length, stdout) == length && fflush(stdout) == 0) result = 0;
            clear_secret(data, length);
            SecKeychainItemFreeContent(NULL, data);
        }
    }
    if (result != 0) fprintf(stderr, "本机 Keychain 操作未完成（%d）\n", (int)status);
    CFRelease(chain);
    return result;
}
