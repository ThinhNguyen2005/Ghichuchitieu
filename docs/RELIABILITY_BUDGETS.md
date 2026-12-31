# NotePay: ngân sách hiệu năng, độ tin cậy và ứng phó sự cố (#125)

Trạng thái: **đề xuất cho nghiệm thu nội bộ; chưa có baseline vật lý hoặc số liệu phát hành**.
Mốc đọc mã: [main 3b9bea5](https://github.com/ThinhNguyen2005/Ghichuchitieu/tree/3b9bea5a037ee713d2081d812603836c0c438e11), 31/12/2026. Đây là snapshot audit mã, không phải HEAD mới nhất. Sau đó [#138](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/138) đã gộp SDK prefetch vào [main 1f714d1](https://github.com/ThinhNguyen2005/Ghichuchitieu/commit/1f714d12d605c7f0775c38ffe4938391720900a1); chỉ thay điều kiện chuẩn bị CI, không tạo baseline hiệu năng app. Đo lại trên SHA tích hợp thực tế.
Phạm vi Full và Play riêng biệt. Hồ sơ này bổ sung [#98](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/98), không thay quyết định kiến trúc, checklist bảo mật, quy trình ký hay môi trường production. Không bật SDK, gửi telemetry hoặc thu thập dữ liệu của người dùng.

## 1. Nguồn hiện có và giới hạn của bằng chứng

| Nguồn chính xác lúc audit | Có thể kết luận | Không được suy ra |
| --- | --- | --- |
| [Android CI trên main](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/.github/workflows/android.yml) | Detekt, lint, JVM test Full/Play, APK debug và connected test API 34 | APK R8 đã nghiệm thu, TTID/TTFD, jank, tỷ lệ crash/ANR thật |
| [#136 · Coverage job 163774655315](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900745226/job/163774655315), head a36d4c2, merge SHA d8e05f1; job success, [ZIP 18303691447](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900745226/artifacts/18303691447) | Đối soát độc lập XML trong ZIP: Full 687/687 JVM tests, domain line/branch 89,8%/67,4%, data 64,5%/47,0%; Play 632/632, domain 90,2%/68,2%, data 61,9%/44,2%. Mỗi flavor chạy 12 Room migration test trên Robolectric (API 34). | Coverage không phải tốc độ hoặc độ tin cậy; Android CI riêng của head này đỏ ([run](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900745243)); không đại diện phiên bản head mới hoặc thiết bị vật lý |
| [#133 · 16 KiB alignment + emulator](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52899587033), head 46f67b7, 2 jobs success; log guest PAGE_SIZE=16384 | Alignment candidate release chưa ký, debug smoke Full/Play emulator Android 15 16 KiB | ARM64 vật lý, signed-upgrade hoặc hiệu năng; Android CI riêng đỏ ([run](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52899587127)) |
| [#137 (#115)](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/137), head f3c1cd7; [smoke cache job 163775354322](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52900959250/job/163775354322) fail | Artifact ghi chỉ bước prime FullDebug 381,754 giây (381.754 s), 0/10 nhóm đo hoàn tất; bộ đọc chứng thư SDK v37 lỗi. | Prime không phải mẫu timed/baseline hay median; chưa kết luận lợi ích cache hoặc giảm thời gian build; không phải đo startup app, cần kết quả head mới |
| [#134 (#116)](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/134), head 53d06f7; [Android CI](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52899209550) success | Candidate giới hạn mã logging, marker fixture, R8 JVM retrace | Không phải app APK retrace/ANR thật, chưa có dashboard hay quyền gửi crash report |
| [#129 (#112)](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/129), head e38d8e1; [Android CI](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52897829214) success | Candidate sửa retry và thông báo thành công giả | Không chứng minh sync với mạng, phiên, quyền và provider thật, hoặc field error rate |
| [#91](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/91), [#101](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/101) | Scope đo Macrobenchmark/baseline profile | Chưa có module Macrobenchmark hoặc lời gọi reportFullyDrawn trên main được audit; thiếu TTFD/frame-overrun baseline |

Checksum SHA-256 ZIP coverage #136 đã đối soát: `3cf4885a2570e2a03676cb01a4858654111e3ef2ab93c89d4896b46ee4238f55`.

Các PR trên là snapshot riêng tại thời điểm kiểm tra; mỗi lần quyết định phát hành phải đối chiếu lại SHA, tree tích hợp, job và artifact, không cộng các kết quả khác commit thành một lần pass.

Đối chiếu source main:

- [MainActivity](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/MainActivity.kt) cài splash; chưa có tín hiệu "nội dung usable" để đo TTFD.
- [app/build.gradle.kts](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/build.gradle.kts) có Full/Play, debug không minify, release minify; build/source/config khác nhau không đem so ngang.
- [SharedWalletSyncWorker](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/worker/SharedWalletSyncWorker.kt) yêu cầu CONNECTED, periodic 15 phút và giới hạn retry; nhánh `else -> Result.success()` có thể che lỗi hết lượt trên main. WorkManager status một mình không phải thành công.
- [SyncOutboxDao](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/data/local/dao/SyncOutboxDao.kt), [SyncOutboxProcessor](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/data/sync/SyncOutboxProcessor.kt), [SyncSummary](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/model/SharedWalletModels.kt) cho biết số pushed/failed, status, retry_count, timestamp, purge SYNCED; dữ liệu có thể chứa thông tin nhạy cảm nên chỉ tính tổng trên fixture.
- [AppLogger](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/core/common/AppLogger.kt) và [NotePayApp](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/NotePayApp.kt) là nguồn logging local; main còn nhận thông điệp/throwable, chưa chứng minh đã khử dữ liệu và không đại diện field crash/ANR. #134 là candidate hardening, không có Crashlytics dependency/production opt-in được phê duyệt.
- [NotePayDatabase](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/data/local/NotePayDatabase.kt) v12 trên main, [DatabaseModule](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/di/DatabaseModule.kt) đăng ký migration; không có destructive fallback. v13/v14 là candidate, phải kiểm schema và đường nâng cấp thực tế.
- [Backup/restore](BACKUP_RESTORE.md) là JSON có phạm vi riêng; import thay thế DB và xóa outbox. Không dùng JSON export như bản sao đầy đủ cho sync đang dở hoặc thay cho snapshot crash nhất quán.

## 2. Ngân sách đo trong lab (provisional)

Các con số dưới đây là **mục tiêu nội bộ để lập kế hoạch**, không phải số đo, cam kết SLA hay gate phần trăm tự động. Chốt sau #91 bằng các vòng có dữ liệu. Đơn vị ms trừ khi ghi khác.

| Chỉ số | Định nghĩa, mẫu/cửa sổ, nguồn | Mục tiêu nội bộ đề xuất | Baseline |
| --- | --- | --- | --- |
| TTID | Từ launch intent tới khung hình đầu; Macrobenchmark StartupTimingMetric, cold/warm riêng, p50/p95, ≥30 launch mỗi mode/mỗi vòng | Cold p95 ≤2.000 trên máy tham chiếu, ≤3.000 trên máy yếu; warm ≤1.000/1.500 | Chưa đo |
| TTFD | Từ launch intent đến `reportFullyDrawn` lúc Home hiển thị dữ liệu local hoặc trạng thái empty hợp lệ và nhận thao tác; không đợi cloud tùy chọn; p50/p95 cùng mẫu TTID | Cold p95 ≤3.000/4.000, warm ≤1.500/2.000; thiếu tín hiệu thì ghi N/A, không dùng TTID thay | Chưa đo/tín hiệu thiếu |
| Frame overrun, jank | FrameTimingMetric trên API ≥31: thời gian hoàn thành vượt deadline của từng frame; âm là còn dư; p50/p95/p99 theo mỗi hành trình, ≥1.000 frame; tỷ lệ frame overrun >0 / tổng frame eligible. CPU duration riêng, không thay overrun bằng FPS trung bình | p95 ≤0 ms và ≤5% frame trễ ở Home scroll, giao dịch, BillSplit; ghi riêng 60/120Hz, animation on/off và Fireflies | Chưa đo |
| Sync lỗi | Lỗi push / (push thành công + lỗi push) theo vòng đồng bộ fixture mạng khỏe; nguồn bộ đếm processor/repository, ≥100 attempted operations trên ≥3 vòng/variant. Tách exception/pull failure/skip/account-blocked; thiếu kết quả hoặc mẫu 0 = N/A. Không gộp cố ý fault injection vào tỷ lệ mạng khỏe | ≤1% lỗi mạng khỏe; bất kỳ báo thành công giả, ghi trùng, mất hàng chờ = dừng ngay; retry phục hồi đúng một mutation cho cùng operation | Chưa đo thật |
| Tuổi outbox | Tuổi = now - created_at_epoch_ms trong hàng PENDING/FAILED, kể cả hết retry, cả max và p95 (n≥20 nếu có). Do enqueue/upsert có thể thay created_at, đây là tuổi hàng hiện tại, không phải tuổi từ thao tác đầu. Clock âm/nhảy/không xác minh = N/A; không có hàng chờ ghi count 0, tuổi N/A | Healthy lab foreground/reconnect phiên hợp lệ: p95 ≤5 phút, còn hàng >15 phút điều tra; fault/outage giữ hàng; quan sát 30 phút sau phục hồi. Periodic WorkManager 15 phút không phải deadline | Chưa đo |
| Crash/ANR lab | Số crash/ANR bất ngờ trên N lần chạy (≥30 launches + ≥20 hành trình mỗi flavor/device) và lần update; Android emulator/device OS, ApplicationExitInfo API ≥30, không lưu raw trace bên ngoài lab | 0 sự cố trong bộ nghiệm thu; ghi mẫu và khoảng thời gian, không gọi là 0% field | Chưa đo signed/device |
| Migration lỗi | Số đường nâng cấp không mở DB đúng schema hoặc sai invariant / số fixture-path đã thử (fresh cài, v1→hiện tại và từng version cũ còn hỗ trợ trực tiếp); Runtime Room MigrationTestHelper + signed in-place upgrade; đối chiếu counts, totals, links, pending outbox, foreign_key_check + integrity_check | 0 lỗi/đường test đã xác minh; bất kỳ mất dữ liệu/cascade sai = NO-GO | CI debug có regression test, signed upgrade chưa đo |
| APK/AAB size | Bytes của artifact cuối theo flavor/variant/chữ ký/ABI hoặc bundle, tool Zip/stat và SHA256; APK ký không so với unsigned hoặc AAB | Baseline absolute sau build đầu; tạm yêu cầu review khi tăng >5% hoặc >1 MiB ở cùng loại artifact; không hạ bảo mật/alignment để giảm byte | Chưa đo bytes/thiếu bộ so sánh |

Mỗi lần đo ghi n, missing samples, phương pháp percentile (nearest-rank nếu tự tính), điều kiện đo và số thô đã làm sạch. Không bỏ cold start chậm, crash hoặc timeout khỏi bảng; ghi censored/failed và lý do. Cảnh báo hồi quy đề xuất: p50 xấu >10% hoặc p95 >15% so baseline cùng thiết bị, **đồng thời** vượt độ dao động quan sát được ở ít nhất hai trong ba vòng paired. Nếu baseline chưa ổn hoặc n thấp, chưa kết luận/gộp dựa vào tỷ lệ; lặp và kiểm trace. Data-loss/security/false-success không có ngưỡng dung sai.

## 3. Baseline theo thiết bị và flavor

| Bản đo | Máy/API/điều kiện | Startup & frame | Sync | Crash/ANR và upgrade | Size |
| --- | --- | --- | --- | --- | --- |
| FullDebug + PlayDebug tách riêng | GitHub API 34 emulator, Android CI | Chưa đo, không làm baseline tốc độ | Chưa đo provider | Unit/instrumentation có báo cáo theo SHA; không phải signed upgrade | Chưa đo |
| FullRelease-like + PlayRelease-like | Máy ARM64 tham chiếu Android 15+ / API thực, cấu hình tương đương release | Chưa đo | Chưa đo | Chưa đo | Chưa đo |
| FullRelease-like + PlayRelease-like | Máy ARM64 cấu hình thấp nhất có thể thuê/mượn, ghi API/model/RAM/refresh thực | Chưa đo | Chưa đo | Chưa đo | Chưa đo |
| FullRelease-like + PlayRelease-like | Android 15 16 KiB x86_64 emulator candidate #133; ARM64 16 KiB còn thiếu | Chưa đo, emulator không đại diện máy vật lý | Chưa đo | 16 KiB pilot smoke riêng, không phải signed upgrade | Chưa đo |

Không đặt model/RAM/API giả vờ đã dùng. Khi có máy ghi model thật (không serial/IMEI), API/build, RAM, ABI, refresh Hz, page size, thermal/battery, compilation/profile mode, app settings, SHA và APK digest. Nghiệm thu #91: fixture 100/1.000/10.000 giao dịch giả dưới cùng currency, seed và tổng đã biết; test xen baseline/candidate 3 vòng một thiết bị, mỗi vòng ≥30 cold và warm, giữ cấu hình nhiệt/pin/refresh, app process state và offline/online giống nhau. Không tính Gradle build, cài APK hoặc tải dependencies vào startup. Tắt thiết lập giả lập sau đo.

- Tạo benchmark target **release-like/profileable, không debuggable**, ký bằng khóa lab được phép; không thêm quyền hay khóa thật, không dùng test fixture trên application ID đang giữ dữ liệu thật. #91 sở hữu module benchmark; chưa có task để chạy trên main. Sau khi module được duyệt: chạy task connected <flavor> benchmark do Gradle tasks xác nhận, `StartupTimingMetric`/ `FrameTimingMetric`, xuất JSON/Perfetto đã làm sạch. Chỉ đặt reportFullyDrawn khi màn đầu thực sự usable. `adb shell am start -W` chỉ smoke tương đối, không ghi TotalTime/WaitTime là TTFD hoặc số chuẩn Macrobenchmark.
- Lab sync: local DB với account/operation giả, local Supabase hoặc provider test được cấp quyền riêng (không production). Tạo offline → reconnect, session hết hạn, permission 403, retry exhausted, ACK chậm/đến trùng, process restart. Đối chiếu số hàng/tổng giả local↔remote, mutation đúng một lần, account isolation trước/sau. Đếm vòng thiếu kết quả riêng. Nếu provider chưa sẵn sàng, ghi local-only; không coi mocked HTTP là provider thật.
- Lab migration: chạy `./gradlew :app:testFullDebugUnitTest --tests '*DatabaseMigrationTest*' :app:testPlayDebugUnitTest --tests '*DatabaseMigrationTest*'` (kiểm tra suite không bị skip), sau đó cài upgrade đã ký được phép theo #98 trên thiết bị thử có fixture và cùng signing lineage; không uninstall/clear app giữa hai phiên bản, không dùng fallback xóa DB, xác minh các đường migration đang hỗ trợ.
- Release size: xem [release workflow kiểm ký/hash](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/.github/workflows/android-release.yml), **không tự chạy tag/publish**. Trong môi trường release lab được phép dùng `./gradlew :app:assembleFullRelease :app:assemblePlayRelease :app:bundlePlayRelease`; ghi `wc -c < "$artifact"`, `sha256sum "$artifact"` cho APK Full/Play và AAB riêng, xác minh chữ ký `apksigner verify --verbose` cho APK, không đăng cert/mapping/keystore; ghi trạng thái ký. Scan 16 KiB riêng theo #133; APK universal không thay kích thước tải Play split.

## 4. Sau phát hành (không áp dụng vào lab)

Play Console Android vitals: user-perceived crash/ANR = phần người dùng hoạt động trong ngày bị ít nhất một sự cố loại tương ứng. Đọc aggregate do Play cung cấp, tách version/device model, ghi ngày + cửa sổ 28 ngày và mẫu active users nếu dashboard có; nếu bị ẩn/nhỏ, ghi thiếu chứ không sửa thành 0. Mục tiêu cảnh báo nội bộ đề xuất: crash <0,5%, ANR <0,2%, ngưỡng chặn mở rộng phải xét mẫu và lỗi có thể tái hiện. Một P0 không cần chờ đủ mẫu. Không cộng số phiên Crashlytics vào số user-day của Play. Full sideload không có Play Console field coverage tương đương. Chỉ ghi field metrics cho Full nếu có nguồn được phê duyệt riêng theo #116; hiện không có.

Google Play công bố ngưỡng hành vi xấu tổng thể crash 1,09%, ANR 0,47%, theo từng model điện thoại đều 8%. Startup excessive theo TTID cold ≥5s, warm ≥2s, hot ≥1,5s. Đây là ngưỡng cửa hàng, **không phải** tiêu chí nghiệm thu nội bộ hay giới hạn được phép chạm tới. Kiểm tra lại chính sách trước release; [Android vitals](https://developer.android.com/google/play/vitals), [startup](https://developer.android.com/google/play/vitals/launch-time).

Không thu thập từ thiết bị người dùng để lấp baseline. Các event/raw stack có thể chứa tên, số tiền, email, URI, token, OCR hoặc thông báo; không đăng logcat/Perfetto raw, provider response, mapping, payload_json, last_error, operation/account/wallet ID. Theo #134 chỉ dùng mã kỹ thuật hữu hạn và tổng hợp được kiểm tra; raw tài liệu nếu cần chỉ trên fixture lab, lưu riêng theo quyền. Không thêm telemetry hay quyền gửi dữ liệu khi làm tài liệu này.

## 5. Runbook: chặn rollout, bảo toàn dữ liệu, điều tra

Owner đề xuất: người phụ trách release giữ quyết định dừng/mở, người phụ trách Android/DB rà schema và snapshot, người phụ trách sync kiểm phiên/quyền/provider. Ghi owner thật trong ticket khi bắt đầu; không giả đã có on-call. Ghi SHA, variant, device/API, cửa sổ và tình huống tối thiểu; lập issue mức độ ảnh hưởng dựa vào bằng chứng. Chỉ sửa trên nhánh riêng, cấm thử với tài khoản/DB thật nếu chưa được duyệt.

### A. Sync kẹt/false-green

1. Dừng mở rộng nếu mất dữ liệu, thao tác trùng, sai account hoặc thông báo đã sync trong khi còn pending/failed. Xác nhận mạng, phiên, quyền, app foreground/background và lỗi provider; đừng dựa vào Worker Success một mình.
2. Trên bản fixture, đếm PENDING/FAILED và retryable/exhausted riêng, tuổi hàng lâu nhất và clock bất thường. Giữ payload, relationship, operation ID; không log nội dung hàng, không xóa/purge outbox hay reset DB/logout ép khi còn thao tác. Pause rollout ở kênh phân phối được phép, không đổi production hoặc lịch worker từ xa.
3. Kiểm tra nguyên nhân #108/#112. 401: cần phiên hợp lệ, không đốt retry. 403: giữ hàng, cần quyền thực được xác minh. Lỗi transient: bounded retry; khi exhausted hiển thị cần thử lại/nhờ hỗ trợ, không loop. App repair phải dùng lại identity và tuple đúng, không dùng SQL thủ công để sửa status/đẩy hàng trên máy người dùng.
4. Recovery test: fixture cùng operation → explicit retry đúng flow → ACK trễ/trùng → local và remote khớp counts/totals/version; không còn pending trên queue đã đủ quyền và mạng, không gửi chéo tài khoản, xác nhận restart. Nếu không chứng minh được, vẫn NO-GO.

### B. Migration lỗi / mất dữ liệu

1. Dừng rollout ngay. Không uninstall, clear storage, destructive fallback, downgrade dB schema, tự import JSON hoặc ghi đè WAL/SHM.
2. Bảo toàn bản đang dùng và bản ảnh DB có tính nhất quán (gồm WAL nếu chưa checkpoint) bằng công cụ sao lưu được phép; chỉ tạo backup từ tài khoản thật khi chủ sở hữu cho phép và lưu kín. JSON export không bảo toàn pending outbox, session, toàn bộ metadata; không coi backup JSON là đầy đủ. Trong lab dùng fixture + digest và SQLite backup API khi DB đã nhất quán.
3. Đối chiếu version trước/sau, đúng schema exported compiler, chuỗi migration, foreign key/integrity, row counts, totals, reconciliation links và pending outbox. Tái hiện trên **bản sao**, test failure giữa migration và rollback, thử path skipped-version. Không đổi lịch sử migration đã phát hành để ứng phó; dùng forward repair có kiểm chứng từ version thực tế.
4. Xác minh trên bản sao upgrade thật cùng signer; xác nhận dữ liệu theo invariants, cả reopen sau restart và backup restore phù hợp. Nếu DB đã migrate mới thì APK cũ có thể không mở được; ưu tiên bản fix tiến tới version mới, không xóa DB để "khôi phục". Chỉ dừng mở rộng, không tự publish.

### C. Crash/ANR sau cập nhật

1. Dừng rollout nếu startup loop, không vào được chức năng trọng yếu, migration crash, crash sau update tái hiện hoặc nghi mất dữ liệu. Không yêu cầu người dùng thử xóa data hoặc lặp crash nhiều lần. Giữ version code, SHA, variant, API và tình huống chính xác.
2. Trên thiết bị lab riêng giữ fixture trước update, kiểm signature lineage, R8 và mapping đúng APK SHA/flavor (giữ private). Repro fresh/upgrade, cold/warm, offline/online; tách ANR UI thread và crash/exit/kill (OS ApplicationExitInfo trên API hỗ trợ). Loại dữ liệu nhạy cảm khỏi trích đoạn; #116 kiểm marker, không kích hoạt SDK.
3. Dò stack bằng mapping đúng trên máy được phép; nếu chưa chứng minh cùng binary/map thì không chẩn đoán theo tên obfuscated. So các thay đổi startup, DB mở, worker, provider và ABI/16 KiB; không suy diễn từ một log thiếu.
4. Sau bản fix chạy lại đúng fixture/device/API và các kịch bản quanh lỗi với R8, migration/integrity + totals + outbox sau restart. Nếu bản cũ đọc schema mới không an toàn, gửi forward fix ký hợp lệ khi được duyệt. Theo dõi cohort mới nếu có số thực; chưa có field data thì chỉ kết luận lab.

## 6. Diễn tập và bàn giao cho #98

Chạy `python3 -B docs/qa/notepay_reliability_drill.py` từ checkout. Script không nhận đường dẫn DB, chỉ tạo fixture synthetic theo export Room v12, không dùng app/SDK/ADB/network. Ba tình huống:

- Queue bị stuck: một PENDING, một FAILED đã hết retry, một SYNCED; tổng outstanding 2 và tuổi hàng lâu nhất 600.000 ms, không tính SYNCED; clock lỗi hoặc queue rỗng trả tuổi chưa xác định; không sửa hàng khi đọc.
- Migration mô phỏng: tạo DDL và đổi version trong transaction, chèn khóa trùng chủ động gây abort. Sau rollback kỳ vọng version 12, không schema dở, dữ liệu pending nguyên và integrity/FK OK. Không phải migration Room thực tế.
- Process mô phỏng: process SQLite fixture ghi hàng trong WAL rồi thoát bất thường sau commit; mở lại vẫn một PENDING cùng count và integrity/FK OK. Không phải Android crash/ANR hay remote ack/retry thật.

Kết quả chạy tại thời điểm soạn: **3/3 synthetic SQLite 3.55.0 pass**. In output không có payload thật. Room/WorkManager, physical device, app update/crash/ANR, signed release, provider và dữ liệu field vẫn **NOT RUN**. Diễn tập kiểm quyết định bảo toàn dữ liệu và phương pháp đọc count, không chứng minh sản phẩm đã sửa lỗi.

Gắn tài liệu + link run/commit của PR này vào #98 (Refs #98 trong PR). Khi nghiệm thu tạo một mục báo cáo/biên bản trên #98 (không upload dữ liệu cá nhân):

```text
SHA + tree / variant + version + APK SHA256 / signer class / lab or field
Device model/API/ABI/page size/refresh/thermal (không serial); test runner/version
Fixture seed + row counts + expected totals; fresh or source→target schema
Metric | n (attempted/completed/failed/missing) | window | baseline | candidate | delta
TTID/TTFD cold,warm p50,p95; frame p50,p95,p99,late/eligible; size bytes
Sync push/error count + pending/failed/exhausted count + age/clock status
Crash/ANR observed/N + window; migration failed/attempted + integrity + totals + link counts
CI run/job / artifact sanitized SHA / evidence type (fixture, emulator, device, field)
Incident drill expected vs actual / recovery confirmation / no data loss
GO/NO-GO / owner / next check / missing evidence / rollback or forward-fix plan
```

**Dừng mở rộng thử nghiệm** khi: bất kỳ dữ liệu mất/trùng/sai account, bypass RLS, migration/upgrade fail, crash/ANR bất ngờ ở luồng trọng yếu, false-green sync, artifact signature or 16 KiB integrity fail, missing required test/variant, hoặc hồi quy hiệu năng vượt budget provisional và dao động nền đã đo. Tách gate chức năng/security khỏi budget chờ số. Chỉ có fixture debug thì NO-GO cho mở rộng release; signed Full/Play, real-device acceptance, review privacy và rollback/forward path đều phải đủ. Hủy thử nghiệm bằng dừng rollout hoặc chỉ chạy lab đang được phép, không tự deploy. Revert PR tài liệu/script nếu cần; runtime/production không đổi.

Nguồn kỹ thuật chính thức: [Macrobenchmark metrics](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics), [ANR/ApplicationExitInfo](https://developer.android.com/topic/performance/vitals/anr), [Room migration testing](https://developer.android.com/training/data-storage/room/migrating-db-versions), [APK signing verification](https://developer.android.com/tools/apksigner), [Android vitals](https://developer.android.com/google/play/vitals). Số budget nội bộ do proposal này đặt để thảo luận, không phải khuyến nghị số bắt buộc từ Google.
