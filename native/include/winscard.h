#ifndef WINSCARD_H
#define WINSCARD_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef int32_t LONG;
typedef uint32_t DWORD;
typedef uint8_t BYTE;
typedef uintptr_t SCARDCONTEXT;
typedef uintptr_t SCARDHANDLE;
typedef char *LPTSTR;
typedef const char *LPCTSTR;

typedef struct {
    DWORD dwProtocol;
    DWORD cbPciLength;
} SCARD_IO_REQUEST;

extern SCARD_IO_REQUEST g_rgSCardT1Pci;
#define SCARD_PCI_T1 (&g_rgSCardT1Pci)

#define SCARD_S_SUCCESS                 0x00000000
#define SCARD_E_INVALID_HANDLE          0x80100003
#define SCARD_E_INVALID_PARAMETER       0x80100004
#define SCARD_E_NO_MEMORY               0x80100006
#define SCARD_E_INSUFFICIENT_BUFFER     0x80100008
#define SCARD_E_UNKNOWN_READER          0x80100009
#define SCARD_E_NO_SMARTCARD            0x8010000E
#define SCARD_E_PROTO_MISMATCH          0x8010000F
#define SCARD_E_NOT_TRANSACTED          0x80100016
#define SCARD_E_READER_UNAVAILABLE      0x80100017
#define SCARD_E_NO_SERVICE              0x8010001D
#define SCARD_E_SERVICE_STOPPED         0x8010001E
#define SCARD_E_UNSUPPORTED_FEATURE     0x8010001F
#define SCARD_E_NO_READERS_AVAILABLE    0x8010002E

#define SCARD_SCOPE_USER                0
#define SCARD_SCOPE_SYSTEM              2

#define SCARD_SHARE_EXCLUSIVE           1
#define SCARD_SHARE_SHARED              2
#define SCARD_SHARE_DIRECT              3

#define SCARD_PROTOCOL_T0               1
#define SCARD_PROTOCOL_T1               2
#define SCARD_PROTOCOL_RAW              4

#define SCARD_LEAVE_CARD                0
#define SCARD_RESET_CARD                1
#define SCARD_UNPOWER_CARD              2
#define SCARD_EJECT_CARD                3

LONG SCardEstablishContext(DWORD dwScope,
                           const void *pvReserved1,
                           const void *pvReserved2,
                           SCARDCONTEXT *phContext);

LONG SCardReleaseContext(SCARDCONTEXT hContext);

LONG SCardListReaders(SCARDCONTEXT hContext,
                      const char *mszGroups,
                      char *mszReaders,
                      DWORD *pcchReaders);

LONG SCardConnect(SCARDCONTEXT hContext,
                  const char *szReader,
                  DWORD dwShareMode,
                  DWORD dwPreferredProtocols,
                  SCARDHANDLE *phCard,
                  DWORD *pdwActiveProtocol);

LONG SCardDisconnect(SCARDHANDLE hCard, DWORD dwDisposition);

LONG SCardTransmit(SCARDHANDLE hCard,
                   const SCARD_IO_REQUEST *pioSendPci,
                   const BYTE *pbSendBuffer,
                   DWORD cbSendLength,
                   SCARD_IO_REQUEST *pioRecvPci,
                   BYTE *pbRecvBuffer,
                   DWORD *pcbRecvLength);

#ifdef __cplusplus
}
#endif

#endif
