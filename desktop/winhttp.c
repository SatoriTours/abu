/* WinHTTP callbacks never enter Nim or retain a pointer into a Job. The
   network worker waits in short slices, and can close an outstanding request
   without waiting for DNS, the server or the next SSE frame. */
#define _WIN32_WINNT 0x0a00
#include <windows.h>
#include <winhttp.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    HINTERNET session, connection, request;
    HANDLE ready;
    DWORD status, count, code;
    WCHAR mime[256];
    BYTE data[16384];
    BYTE body[];
} Exchange;

static void release(Exchange *x) {
    CloseHandle(x->ready);
    free(x);
}

static void CALLBACK notify(HINTERNET h, DWORD_PTR context, DWORD status,
                            void *info, DWORD size) {
    Exchange *x = (Exchange *)context;
    if (!x) return;
    switch (status) {
    case WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING:
        /* Last notification, including after an asynchronous cancellation. */
        release(x);
        return;
    case WINHTTP_CALLBACK_STATUS_DATA_AVAILABLE:
        size = *(DWORD *)info;
        /* fall through */
    case WINHTTP_CALLBACK_STATUS_READ_COMPLETE:
    case WINHTTP_CALLBACK_STATUS_HEADERS_AVAILABLE:
    case WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE:
    case WINHTTP_CALLBACK_STATUS_REQUEST_ERROR:
        x->count = size;
        x->status = status;
        SetEvent(x->ready);
    }
}

void abuHttpClose(void *p) {
    Exchange *x = p;
    HINTERNET session = x->session, connection = x->connection;
    WinHttpCloseHandle(x->request); /* may free x inline */
    WinHttpCloseHandle(connection);
    WinHttpCloseHandle(session);
}

void *abuHttpStart(const WCHAR *host, int port, int tls, const WCHAR *verb,
                   const WCHAR *path, const WCHAR *headers, const void *body, int len) {
    DWORD retries = 1, policy = WINHTTP_AUTOLOGON_SECURITY_LEVEL_HIGH;
    DWORD disable = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES |
                    WINHTTP_DISABLE_AUTHENTICATION | WINHTTP_DISABLE_KEEP_ALIVE;
    Exchange *x = calloc(1, sizeof(*x) + len);
    if (!x) return NULL;
    DWORD_PTR context = (DWORD_PTR)x;
    x->ready = CreateEventW(NULL, FALSE, FALSE, NULL);
    if (!x->ready) goto fail;
    x->session = WinHttpOpen(L"Abu Desktop", WINHTTP_ACCESS_TYPE_NO_PROXY,
                             NULL, NULL, WINHTTP_FLAG_ASYNC);
    if (!x->session ||
        !WinHttpSetTimeouts(x->session, 10000, 10000, 20000, 150000) ||
        !WinHttpSetOption(x->session, WINHTTP_OPTION_CONNECT_RETRIES, &retries, sizeof retries))
        goto fail;
    x->connection = WinHttpConnect(x->session, host, (INTERNET_PORT)port, 0);
    if (!x->connection) goto fail;
    /* Use Schannel defaults for trust + host verification. The path is
       already percent-encoded by the closed route builder. */
    x->request = WinHttpOpenRequest(x->connection, verb, path, NULL, NULL, NULL,
        WINHTTP_FLAG_ESCAPE_DISABLE | (tls ? WINHTTP_FLAG_SECURE : 0));
    if (!x->request ||
        !WinHttpSetOption(x->request, WINHTTP_OPTION_DISABLE_FEATURE, &disable, sizeof disable) ||
        !WinHttpSetOption(x->request, WINHTTP_OPTION_AUTOLOGON_POLICY, &policy, sizeof policy) ||
        !WinHttpAddRequestHeaders(x->request, headers, (DWORD)-1, WINHTTP_ADDREQ_FLAG_ADD) ||
        !WinHttpSetOption(x->request, WINHTTP_OPTION_CONTEXT_VALUE, &context, sizeof context) ||
        WinHttpSetStatusCallback(x->request, notify,
            WINHTTP_CALLBACK_FLAG_ALL_COMPLETIONS | WINHTTP_CALLBACK_FLAG_HANDLES, 0)
            == WINHTTP_INVALID_STATUS_CALLBACK)
        goto fail;
    if (len) memcpy(x->body, body, len);
    /* Exactly one send. In particular, never handle RESEND_REQUEST by replay. */
    if (!WinHttpSendRequest(x->request, NULL, 0, len ? x->body : NULL, len, len, context)) {
        abuHttpClose(x);
        return NULL;
    }
    return x;
fail:
    if (x->request) WinHttpCloseHandle(x->request);
    if (x->connection) WinHttpCloseHandle(x->connection);
    if (x->session) WinHttpCloseHandle(x->session);
    release(x);
    return NULL;
}

/* 0 pending, -1 failure, 1 headers, 2 data (zero bytes = EOF). */
int abuHttpNext(void *p, int *value, void **data) {
    Exchange *x = p;
    DWORD size = sizeof(x->code);
    switch (WaitForSingleObject(x->ready, 25)) {
    case WAIT_TIMEOUT: return 0;
    case WAIT_OBJECT_0: break;
    default: return -1;
    }
    switch (x->status) {
    case WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE:
        return WinHttpReceiveResponse(x->request, NULL) ? 0 : -1;
    case WINHTTP_CALLBACK_STATUS_HEADERS_AVAILABLE:
        if (!WinHttpQueryHeaders(x->request, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                                 NULL, &x->code, &size, NULL)) return -1;
        size = sizeof x->mime;
        if (!WinHttpQueryHeaders(x->request, WINHTTP_QUERY_CONTENT_TYPE,
                                 NULL, x->mime, &size, NULL)) x->mime[0] = 0;
        *value = (int)x->code;
        *data = x->mime;
        return 1;
    case WINHTTP_CALLBACK_STATUS_DATA_AVAILABLE:
        if (x->count) {
            DWORD n = x->count < sizeof x->data ? x->count : sizeof x->data;
            return WinHttpReadData(x->request, x->data, n, NULL) ? 0 : -1;
        }
        /* fall through: no remaining body */
    case WINHTTP_CALLBACK_STATUS_READ_COMPLETE:
        *value = (int)x->count;
        *data = x->data;
        return 2;
    default: return -1;
    }
}

int abuHttpRead(void *p) {
    Exchange *x = p;
    /* A large read can wait across chunk boundaries, hiding SSE deltas
       until the final chunk. Only request bytes already available. */
    return WinHttpQueryDataAvailable(x->request, NULL);
}
