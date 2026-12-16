/*
 * Minimal WinSCard client for coax pcsc.
 *
 * libaribb25 only needs SCardEstablishContext, SCardListReaders,
 * SCardConnect, SCardTransmit, SCardDisconnect and SCardReleaseContext.
 * coax pcsc serves the pcsc-lite client protocol on a Unix socket; this file
 * implements those six calls against it, so libaribb25 can keep its existing
 * B-CAS card code without pulling in pcsc-lite for Android.
 */

#include "winscard.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

SCARD_IO_REQUEST g_rgSCardT1Pci = { SCARD_PROTOCOL_T1, sizeof(SCARD_IO_REQUEST) };

#define CMD_ESTABLISH_CONTEXT 0x01
#define CMD_RELEASE_CONTEXT   0x02
#define CMD_CONNECT           0x04
#define CMD_DISCONNECT        0x06
#define CMD_TRANSMIT          0x09
#define CMD_VERSION           0x11
#define CMD_GET_READERS_STATE 0x12

#define READER_STATE_LEN 184
#define MAX_READERS 16
#define READERS_STATE_BYTES (READER_STATE_LEN * MAX_READERS)

static int g_socket = -1;
static uint32_t g_context = 0;

static void put32(uint8_t *buffer, size_t word_index, uint32_t value)
{
    buffer[word_index * 4 + 0] = (uint8_t)(value & 0xff);
    buffer[word_index * 4 + 1] = (uint8_t)((value >> 8) & 0xff);
    buffer[word_index * 4 + 2] = (uint8_t)((value >> 16) & 0xff);
    buffer[word_index * 4 + 3] = (uint8_t)((value >> 24) & 0xff);
}

static uint32_t get32(const uint8_t *buffer, size_t word_index)
{
    return (uint32_t)buffer[word_index * 4 + 0]
         | ((uint32_t)buffer[word_index * 4 + 1] << 8)
         | ((uint32_t)buffer[word_index * 4 + 2] << 16)
         | ((uint32_t)buffer[word_index * 4 + 3] << 24);
}

static int write_all(int fd, const void *data, size_t length)
{
    const uint8_t *cursor = (const uint8_t *)data;
    while (length > 0) {
        ssize_t written = send(fd, cursor, length, 0);
        if (written < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        cursor += written;
        length -= (size_t)written;
    }
    return 0;
}

static int read_all(int fd, void *data, size_t length)
{
    uint8_t *cursor = (uint8_t *)data;
    while (length > 0) {
        ssize_t got = recv(fd, cursor, length, 0);
        if (got == 0) {
            return -1;
        }
        if (got < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        cursor += got;
        length -= (size_t)got;
    }
    return 0;
}

static const char *socket_path(void)
{
    const char *path = getenv("PCSCLITE_CSOCK_NAME");
    if (path != NULL && path[0] != '\0') {
        return path;
    }
    path = getenv("COAX_PCSC_SOCKET");
    if (path != NULL && path[0] != '\0') {
        return path;
    }
    return "/data/local/tmp/pcscd.comm";
}

static int send_command(uint32_t command, const void *body, uint32_t body_length)
{
    uint8_t header[8];
    put32(header, 0, body_length);
    put32(header, 1, command);
    if (write_all(g_socket, header, sizeof(header)) != 0) {
        return -1;
    }
    if (body_length > 0 && body != NULL) {
        if (write_all(g_socket, body, body_length) != 0) {
            return -1;
        }
    }
    return 0;
}

static int open_socket(void)
{
    const char *path = socket_path();
    struct sockaddr_un address;
    uint8_t version[12];

    if (g_socket >= 0) {
        return 0;
    }

    g_socket = socket(AF_UNIX, SOCK_STREAM, 0);
    if (g_socket < 0) {
        return -1;
    }

    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(address.sun_path)) {
        close(g_socket);
        g_socket = -1;
        return -1;
    }
    strcpy(address.sun_path, path);

    if (connect(g_socket, (struct sockaddr *)&address, sizeof(address)) != 0) {
        close(g_socket);
        g_socket = -1;
        return -1;
    }

    memset(version, 0, sizeof(version));
    put32(version, 0, 4);
    put32(version, 1, 6);
    if (send_command(CMD_VERSION, version, sizeof(version)) != 0
            || read_all(g_socket, version, sizeof(version)) != 0
            || get32(version, 2) != 0) {
        close(g_socket);
        g_socket = -1;
        return -1;
    }
    return 0;
}

LONG SCardEstablishContext(DWORD dwScope,
                           const void *pvReserved1,
                           const void *pvReserved2,
                           SCARDCONTEXT *phContext)
{
    uint8_t body[12];
    LONG result;

    (void)pvReserved1;
    (void)pvReserved2;

    if (phContext == NULL) {
        return SCARD_E_INVALID_PARAMETER;
    }
    if (open_socket() != 0) {
        return SCARD_E_NO_SERVICE;
    }

    memset(body, 0, sizeof(body));
    put32(body, 0, dwScope);
    if (send_command(CMD_ESTABLISH_CONTEXT, body, sizeof(body)) != 0
            || read_all(g_socket, body, sizeof(body)) != 0) {
        return SCARD_E_NO_SERVICE;
    }

    result = (LONG)get32(body, 2);
    if (result == SCARD_S_SUCCESS) {
        g_context = get32(body, 1);
        *phContext = (SCARDCONTEXT)g_context;
    }
    return result;
}

LONG SCardReleaseContext(SCARDCONTEXT hContext)
{
    uint8_t body[8];
    LONG result;

    if (hContext == 0) {
        return SCARD_E_INVALID_HANDLE;
    }
    if (g_socket < 0) {
        return SCARD_E_NO_SERVICE;
    }

    memset(body, 0, sizeof(body));
    put32(body, 0, (uint32_t)hContext);
    if (send_command(CMD_RELEASE_CONTEXT, body, sizeof(body)) != 0
            || read_all(g_socket, body, sizeof(body)) != 0) {
        return SCARD_E_NO_SERVICE;
    }
    result = (LONG)get32(body, 1);
    if (result == SCARD_S_SUCCESS) {
        g_context = 0;
    }
    return result;
}

LONG SCardListReaders(SCARDCONTEXT hContext,
                      const char *mszGroups,
                      char *mszReaders,
                      DWORD *pcchReaders)
{
    uint8_t *states;
    DWORD required;
    DWORD offset;
    int index;

    (void)mszGroups;

    if (pcchReaders == NULL) {
        return SCARD_E_INVALID_PARAMETER;
    }
    if (g_socket < 0) {
        return SCARD_E_NO_SERVICE;
    }

    states = (uint8_t *)malloc(READERS_STATE_BYTES);
    if (states == NULL) {
        return SCARD_E_NO_MEMORY;
    }
    if (send_command(CMD_GET_READERS_STATE, NULL, 0) != 0
            || read_all(g_socket, states, READERS_STATE_BYTES) != 0) {
        free(states);
        return SCARD_E_NO_SERVICE;
    }

    required = 1;
    for (index = 0; index < MAX_READERS; index++) {
        const char *name = (const char *)(states + index * READER_STATE_LEN);
        if (name[0] != '\0') {
            required += (DWORD)strlen(name) + 1;
        }
    }

    if (mszReaders == NULL) {
        *pcchReaders = required;
        free(states);
        return SCARD_S_SUCCESS;
    }
    if (*pcchReaders < required) {
        *pcchReaders = required;
        free(states);
        return SCARD_E_INSUFFICIENT_BUFFER;
    }

    offset = 0;
    for (index = 0; index < MAX_READERS; index++) {
        const char *name = (const char *)(states + index * READER_STATE_LEN);
        size_t length;
        if (name[0] == '\0') {
            continue;
        }
        length = strlen(name);
        memcpy(mszReaders + offset, name, length + 1);
        offset += (DWORD)length + 1;
    }
    mszReaders[offset] = '\0';
    *pcchReaders = offset + 1;
    free(states);

    return offset == 0 ? SCARD_E_NO_READERS_AVAILABLE : SCARD_S_SUCCESS;
}

LONG SCardConnect(SCARDCONTEXT hContext,
                  const char *szReader,
                  DWORD dwShareMode,
                  DWORD dwPreferredProtocols,
                  SCARDHANDLE *phCard,
                  DWORD *pdwActiveProtocol)
{
    uint8_t body[152];
    LONG result;
    size_t readerLength;

    if (szReader == NULL || phCard == NULL || pdwActiveProtocol == NULL) {
        return SCARD_E_INVALID_PARAMETER;
    }
    if (g_socket < 0) {
        return SCARD_E_NO_SERVICE;
    }

    memset(body, 0, sizeof(body));
    put32(body, 0, (uint32_t)hContext);
    readerLength = strlen(szReader);
    if (readerLength > 127) {
        readerLength = 127;
    }
    memcpy(body + 4, szReader, readerLength);
    put32(body, 33, dwShareMode);
    put32(body, 34, dwPreferredProtocols);

    if (send_command(CMD_CONNECT, body, sizeof(body)) != 0
            || read_all(g_socket, body, sizeof(body)) != 0) {
        return SCARD_E_NO_SERVICE;
    }

    result = (LONG)get32(body, 37);
    if (result == SCARD_S_SUCCESS) {
        *phCard = (SCARDHANDLE)get32(body, 35);
        *pdwActiveProtocol = get32(body, 36);
    }
    return result;
}

LONG SCardDisconnect(SCARDHANDLE hCard, DWORD dwDisposition)
{
    uint8_t body[12];

    if (hCard == 0) {
        return SCARD_E_INVALID_HANDLE;
    }
    if (g_socket < 0) {
        return SCARD_E_NO_SERVICE;
    }

    memset(body, 0, sizeof(body));
    put32(body, 0, (uint32_t)hCard);
    put32(body, 1, dwDisposition);
    if (send_command(CMD_DISCONNECT, body, sizeof(body)) != 0
            || read_all(g_socket, body, sizeof(body)) != 0) {
        return SCARD_E_NO_SERVICE;
    }
    return (LONG)get32(body, 2);
}

LONG SCardTransmit(SCARDHANDLE hCard,
                   const SCARD_IO_REQUEST *pioSendPci,
                   const BYTE *pbSendBuffer,
                   DWORD cbSendLength,
                   SCARD_IO_REQUEST *pioRecvPci,
                   BYTE *pbRecvBuffer,
                   DWORD *pcbRecvLength)
{
    uint8_t body[32];
    LONG result;
    DWORD answerLength;

    (void)pioSendPci;

    if (hCard == 0 || pbSendBuffer == NULL || pbRecvBuffer == NULL
            || pcbRecvLength == NULL) {
        return SCARD_E_INVALID_PARAMETER;
    }
    if (g_socket < 0) {
        return SCARD_E_NO_SERVICE;
    }

    memset(body, 0, sizeof(body));
    put32(body, 0, (uint32_t)hCard);
    put32(body, 1, SCARD_PROTOCOL_T1);
    put32(body, 3, cbSendLength);
    put32(body, 6, *pcbRecvLength);

    if (send_command(CMD_TRANSMIT, body, sizeof(body)) != 0
            || write_all(g_socket, pbSendBuffer, cbSendLength) != 0
            || read_all(g_socket, body, sizeof(body)) != 0) {
        return SCARD_E_NO_SERVICE;
    }

    result = (LONG)get32(body, 7);
    answerLength = get32(body, 6);
    if (result != SCARD_S_SUCCESS) {
        return result;
    }
    if (answerLength > *pcbRecvLength) {
        return SCARD_E_INSUFFICIENT_BUFFER;
    }
    if (answerLength > 0) {
        if (read_all(g_socket, pbRecvBuffer, answerLength) != 0) {
            return SCARD_E_NO_SERVICE;
        }
    }
    *pcbRecvLength = answerLength;
    if (pioRecvPci != NULL) {
        pioRecvPci->dwProtocol = get32(body, 4);
    }
    return SCARD_S_SUCCESS;
}
