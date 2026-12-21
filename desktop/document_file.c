/* A chosen file is snapshotted once, on the worker. Never follow a final
   symlink, read a device/FIFO, or silently send the prefix of a growing file. */
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wchar.h>
int abuReadDocument(const char *path, char *data, int limit) {
    wchar_t name[32768] = {0};
    if (!MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, path, -1, name, 32768)
        || name[1] != L':' || name[2] != L'\\' || wcschr(name + 2, L':')) return -1;
    wchar_t drive[] = {name[0], L':', L'\\', 0};
    if (GetDriveTypeW(drive) != DRIVE_FIXED) return -1;
    HANDLE file = CreateFileW(name, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_SEQUENTIAL_SCAN, NULL);
    if (file == INVALID_HANDLE_VALUE) return -1;
    BY_HANDLE_FILE_INFORMATION info;
    int result = -1;
    if (GetFileType(file) != FILE_TYPE_DISK || !GetFileInformationByHandle(file, &info)
        || info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY))
        goto done;
    if (info.nFileSizeHigh || info.nFileSizeLow > (DWORD)limit) { result = -2; goto done; }
    DWORD n, at = 0;
    while (at < info.nFileSizeLow) {
        if (!ReadFile(file, data + at, info.nFileSizeLow - at, &n, NULL) || n == 0) goto done;
        at += n;
    }
    char extra;
    if (ReadFile(file, &extra, 1, &n, NULL) && n == 0) result = (int)at;
done:
    CloseHandle(file);
    return result;
}
#else
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
int abuReadDocument(const char *path, char *data, int limit) {
    int file = open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    if (file < 0) return -1;
    struct stat info;
    int result = -1;
    if (fstat(file, &info) || !S_ISREG(info.st_mode)) goto done;
    if (info.st_size > limit) { result = -2; goto done; }
    int at = 0;
    while (at < info.st_size) {
        ssize_t n = read(file, data + at, (size_t)(info.st_size - at));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) goto done;
        at += (int)n;
    }
    char extra;
    if (read(file, &extra, 1) == 0) result = at;
done:
    close(file);
    return result;
}
#endif
