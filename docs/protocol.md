# TailConnector HTTP/1.1 Clipboard Sync Protocol (v1)

## Overview
TailConnector uses a symmetric peer-to-peer HTTP/1.1 protocol over Tailscale WireGuard interfaces. Every node (Windows or Android) runs both an HTTP server and an HTTP client.

- **Default Port**: `19876` (configurable)
- **Bind Address**: Strictly bound to the local node's Tailscale IPv4 address (`100.x.y.z`), never `0.0.0.0`.
- **Scope**: Plain UTF-8 text (`text/plain`) and clipboard images (`image/png`, `image/jpeg`, `image/webp`, `image/gif`).

---

## Authentication & Peer Authorization
Every incoming request MUST pass both checks:

1. **Same-User Tailnet Peer Check**:
   - Extract the TCP peer IPv4 address from the accepted socket.
   - Verify it matches an entry in the local Tailscale `Peer` map whose `UserID == Self.UserID`.
   - Loopback (`127.0.0.1`) is rejected in production and permitted only inside unit/integration test harnesses.
   - Reject unauthorized IPs with `403 Forbidden`.

2. **Optional Pre-Shared Bearer Token**:
   - If `token` is configured (non-empty string), the request MUST include `Authorization: Bearer <token>`.
   - Token comparison MUST be constant-time.
   - Reject missing or invalid tokens with `401 Unauthorized`.

---

## Endpoints

### `GET /v1/info`
Probes device metadata and capability support.

**Response `200 OK` (`application/json`)**:
```json
{
  "protocol_version": 1,
  "device_id": "nrwmzDS4MF11CNTRL",
  "device_name": "DESKTOP-JFRDKVR",
  "os": "windows",
  "app_version": "0.1.0",
  "capabilities": ["text", "image"]
}
```
- `os`: `"windows"` or `"android"`

---

### `POST /v1/clipboard`
Pushes a clipboard update from an origin device to peers.

**Request Size Limit**:
- Requests exceeding `max_text_bytes` (default `1048576` bytes / 1 MiB, plus JSON overhead up to `max_text_bytes + 4096` bytes) are rejected with `413 Payload Too Large`.

**Request Body (`application/json`)**:
```json
{
  "event_id": "550e8400-e29b-41d4-a716-446655440000",
  "origin_device_id": "nrwmzDS4MF11CNTRL",
  "origin_device_name": "DESKTOP-JFRDKVR",
  "timestamp_ms": 1733292000000,
  "content_type": "text/plain",
  "sha256": "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
  "text": "hello"
}
```

**Validation & Deduplication Rules**:
1. `content_type` MUST be `"text/plain"`.
2. `text.len()` in UTF-8 bytes MUST be `<= max_text_bytes`.
3. `sha256` MUST equal the lowercase hex SHA-256 of `text` UTF-8 bytes (`400 Bad Request` on mismatch).
4. If `origin_device_id == Self.ID`, respond `200 OK` with `{"status":"ignored","reason":"self_origin"}`.
5. If sync is disabled on the receiving node, respond `200 OK` with `{"status":"ignored","reason":"sync_disabled"}`.
6. If `sha256` matches the most recently applied or locally copied hash within the deduplication window (or is already the latest applied hash), respond `200 OK` with `{"status":"ignored","reason":"duplicate"}`.
7. Otherwise, write `text` to the local OS clipboard (with loop suppression active), record as latest payload, and respond:

**Response `200 OK` (`application/json`)**:
```json
{
  "status": "applied",
  "reason": null
}
```
(`status` is `"applied"` or `"ignored"`.)

---

### `GET /v1/clipboard/latest`
Fetches the most recent `ClipboardPayload` held by the remote node (for manual pull or wake-up sync).

**Response**:
- `200 OK` (`application/json`): returns a `ClipboardPayload` object.
- `204 No Content`: when no clipboard payload has been captured or received yet.

---

### `POST /v1/clipboard/image`
Pushes a clipboard image update from an origin device to peers as raw binary bytes.

**Request Size Limit**:
- Empty bodies (`0` bytes) are rejected with `400 Bad Request`.
- Bodies exceeding `max_image_bytes` (default `15728640` bytes / 15 MiB) are rejected with `413 Payload Too Large`.

**Request Headers**:
- `Authorization: Bearer <token>` (when `token` is configured)
- `Content-Type`: one of `image/png`, `image/jpeg`, `image/webp`, `image/gif` (optional parameters like `;charset=...` stripped; case-insensitive)
- `X-TC-Event-Id`: UUID v4 string
- `X-TC-Origin-Device-Id`: Tailscale node ID of origin device
- `X-TC-Origin-Device-Name`: Percent-encoded UTF-8 device name
- `X-TC-Timestamp-Ms`: Unix epoch timestamp in milliseconds
- `X-TC-Sha256`: Lowercase hex SHA-256 of the raw request body bytes

**Request Body**:
- Raw image bytes (`1 <= len <= max_image_bytes`).

**Validation & Deduplication Rules**:
1. Same-user Tailnet peer IP check (`403 Forbidden`) and Bearer token check (`401 Unauthorized`).
2. `Content-Type` MUST be a supported `image/*` MIME (`400 Bad Request` otherwise).
3. Body MUST be non-empty (`400 Bad Request`) and `<= max_image_bytes` (`413 Payload Too Large`).
4. `X-TC-Sha256` MUST equal the lowercase hex SHA-256 of the raw body bytes (`400 Bad Request` on mismatch).
5. If `X-TC-Origin-Device-Id == Self.ID`, respond `200 OK` with `{"status":"ignored","reason":"self_origin"}`.
6. If sync is disabled on the receiving node, respond `200 OK` with `{"status":"ignored","reason":"sync_disabled"}`.
7. If `sha256` matches the most recently applied or locally copied hash, respond `200 OK` with `{"status":"ignored","reason":"duplicate"}`.
8. Otherwise, apply the image to the local OS clipboard (with loop suppression active), record as latest image, and respond `200 OK` with `{"status":"applied","reason":null}`.

---

### `GET /v1/clipboard/image/latest`
Fetches the most recent clipboard image held by the remote node.

**Response**:
- `200 OK`: raw image bytes with `Content-Type` and `X-TC-Event-Id`, `X-TC-Origin-Device-Id`, `X-TC-Origin-Device-Name`, `X-TC-Timestamp-Ms`, `X-TC-Sha256` headers.
- `204 No Content`: when no image payload has been captured or received yet.

---

## Loop Prevention Contract
- **Origin Suppression**: Applying a remote clipboard payload sets a temporary suppression guard on the OS clipboard listener and records the content `sha256`.
- **Content Hash Dedup**: Identical content within the suppression window or matching the last known hash is not re-broadcast.
- **No Forwarding**: Receiving `POST /v1/clipboard` MUST NOT trigger an outgoing broadcast to other peers.
