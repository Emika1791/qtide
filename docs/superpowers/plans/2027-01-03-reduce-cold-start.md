# Reduce Qtide cold start Implementation Plan

**Goal:** ลด latency ของ request แรกหลังเปิด local server และลดผลกระทบเมื่อ Android/Vivo kill process โดยไม่ทำให้ BitChord/LastWave protocol เปลี่ยน

**Architecture:** ให้ `LocalServerService` เริ่ม foreground และ initialize runtime ที่ใช้ร่วมกันก่อนรับ addon traffic พร้อม warm-up แบบเบาและ bounded timeout. คง audio cache บน disk และเพิ่ม readiness state เฉพาะภายใน service; ไม่ทำ full search/download ตอน startup.

**Tech Stack:** Kotlin, Android Foreground Service, coroutines, existing `ProtocolService`, `Handlers`, `AudioCache`, Kotlin tests.

**Spec:** ผู้ใช้ต้องการลดโอกาส cold start เมื่อเปิด server ใหม่ โดยเฉพาะหลัง Android/Vivo kill process.

## Global Constraints

- ห้ามเปลี่ยน response contract ของ `/manifest.json`, `/search`, `/stream` และ `/audio`.
- ห้ามทำ full-track download หรือ search upstream แบบกว้างตอน startup.
- Warm-up ต้องมี timeout และหากล้มเหลวต้องยังเปิด server ได้.
- ห้าม log credential, token, pathKey หรือ media URL.
- ต้องไม่ commit ไฟล์ที่ผู้ใช้ไม่ได้ขอ.

## Review Focus

- Android เรียก service ซ้ำหรือ process ถูก kill: warm-up ต้องไม่สร้าง runtime ซ้ำ.
- Warm-up upstream timeout: server ต้องไม่ค้างและ request ปกติต้องทำงานต่อ.
- User stop/force-stop: แอปต้องไม่อ้างว่าสามารถ override ได้.
- Cache/session ของ service ที่ sign-out แล้ว: ต้องไม่ถูกนำกลับมาใช้.
- Concurrent first requests: ต้องรอ warm-up เดียวกัน ไม่ยิง initialization ซ้ำ.

---

### Task 1: Map service lifecycle and existing readiness hooks

**Files:**
- Inspect: `app/src/main/kotlin/com/qtide/app/service/LocalServerService.kt`
- Inspect: `app/src/main/kotlin/com/qtide/app/service/ServerController.kt`
- Inspect: `app/src/main/kotlin/com/qtide/app/server/ProtocolService.kt`
- Inspect: `core/src/main/kotlin/com/qtide/core/server/Handlers.kt`
- Inspect: `app/src/main/AndroidManifest.xml`

- [x] Identified service start/foreground notification/`START_STICKY` and runtime construction paths.
- [x] Selected module loading as the lightweight operation; it performs no search, resolve, authentication, or media I/O.

### Task 2: Add bounded runtime warm-up

**Files:**
- Modify: existing service lifecycle file identified in Task 1
- Modify: existing protocol/runtime owner identified in Task 1
- Test: existing service/server test location

**Interfaces:**
- Produces one shared, idempotent warm-up operation with states `NOT_STARTED`, `WARMING`, `READY`, `FAILED`.
- Warm-up must be cancellable and have a bounded timeout; failure is recorded but does not prevent server startup.

- [x] Added tests for concurrent callers, initializer failure, and timeout cancellation.
- [x] Implemented idempotent warm-up with `NOT_STARTED/WARMING/READY/FAILED` and a service-lifetime executor.
- [x] Starts after foreground service/server initialization; no full search or audio download.
- [ ] Test execution is blocked by missing Android SDK in this sandbox.

### Task 3: Persist only safe startup metadata and expose timing

**Files:**
- Modify: existing settings/cache/runtime files only if needed
- Test: corresponding unit tests

- [x] Reused the existing disk audio cache; no new persisted session-sensitive metadata was needed.
- [x] Added masked warm-up duration/result diagnostics without credentials, tokens, path keys, or URLs.
- [ ] No separate TTL metadata test was added because no new persisted metadata was introduced.

### Task 4: Verify Android/runtime behavior

- [x] Attempted app unit tests; blocked before compilation by missing Android SDK.
- [x] Attempted core tests; existing `TrackMatcherTest`/Tidal test symbols fail compilation, unrelated to this change.
- [x] `git diff --check` passed and protocol/secret leakage review found no changes to route contracts.
- [x] Branch/status reviewed; no commit or push performed.
