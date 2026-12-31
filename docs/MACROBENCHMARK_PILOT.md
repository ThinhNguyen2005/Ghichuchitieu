# NotePay Macrobenchmark pilot (#91)

Trạng thái: **pilot test harness, chưa phải số đo baseline/pilot nghiệm thu**.
Mã gốc: main `1f714d12d605c7f0775c38ffe4938391720900a1` (CI code baseline); main sau đó có cập nhật docs-only `f78c186`, không coi là baseline hiệu năng. Kết hợp ngân sách/định nghĩa ở #125; #101 có thể dùng chung module khi đánh giá Baseline Profile, chưa triển khai profile hoặc kết luận lợi ích.

## 1. Phạm vi, cách ly

- Android Gradle `:macrobenchmark` dùng `com.android.test`, built-in Kotlin của AGP 9.x, AndroidX [Benchmark 1.5.0](https://developer.android.com/jetpack/androidx/releases/benchmark) và [UI Automator 2.3.0](https://developer.android.com/jetpack/androidx/releases/test-uiautomator) (API UI Automator ổn định đang dùng, không cần API alpha mới). Các version pin ở catalog. Android 14/API 34+ để reset compilation mà giữ fixture, theo [hướng dẫn Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview).
- Chỉ cấu hình module + build type khi chỉ định `-Pnotepay.benchmark=true`. `:app` benchmark init từ release (R8 và shrink resources giữ nguyên), non-debug, profileable shell, ký khóa debug sinh riêng. ABI không strip cho phép smoke x86_64; ghi ABI thực khi đo. Không so kích thước benchmark/unsigned/signed khác cấu hình.
- Android package đích: Full **com.notepay.full.benchmark**, Play **com.notepay.benchmark**; không dùng package của app thường. Chặn dự án có `app/google-services.json` hoặc `app/signing.properties`; BuildConfig cloud/auth strings để trống, benchmark manifest loại INTERNET, microphone và notification permissions. Không đăng nhập, không chạy migration dữ liệu thật, không đọc sao lưu người dùng. Dùng checkout và thiết bị lab riêng.
- `BenchmarkFixtureActivity` chỉ có trong `app/src/benchmark`, exported nhưng bị khóa bằng Android `android.permission.DUMP`, chỉ chấp nhận đúng build type + package + cloud config trống; fixture chỉ nhận ba kích thước cho phép, ngày lab hiện tại và hai nền. APK thật phải có manifest gate non-debug/profileable, DUMP, offline và chứng thư debug; manifest app thường không có fixture/profileable.
- Fixture test kiểm tra caller test APK không có DUMP và Android ném SecurityException khi gọi Activity bình thường, sau đó shell thực sự seed thành công. Đây là **điều cần chạy để xác nhận**, không chỉ đọc manifest.
- Fixture reset duy nhất DB đích benchmark: một ví, đúng 100 / 1.000 / 10.000 Expense trong ngày lab, ID, note, amount cố định theo công thức và kỳ vọng tổng, một BillSplit chưa thu gắn giao dịch cuối. Dữ liệu tổng đã kiểm từ DAO sau transaction; không ghi fixture trong vùng đo. App settings tiếng Anh/light/sand/VND, nền preset warm_silk hoặc minimal_canvas, không ảnh thật, không có tài khoản thật. Ghi ngày + timezone lab để lặp chính xác. Ngày phải khớp ngày thiết bị; không so qua ngày/timezone khác nếu dữ liệu hiển thị không còn tương đương.

## 2. Hành trình thật

| Test | Setup không tính giờ | Vùng đo / điều kiện kết thúc | Chỉ số |
| --- | --- | --- | --- |
| coldStartup/warmStartup | Seed một lần, force-stop lab package, Macrobenchmark quản lý startup mode, Home press ngoài vùng đo | Mở MainActivity, chờ resource tag trên Hero thật chỉ xuất hiện khi Home đã có đúng ví và giao dịch mới nhất của fixture; Home reportFullyDrawn dùng điều kiện đó và draw thực, không phụ thuộc ngôn ngữ. Không chờ timer hay mạng | StartupTimingMetric TTID/TTFD |
| scrollHome | Đưa về Home thật, xác nhận ví fixture | Vuốt tới Recent transactions, vuốt lên/xuống có kiểm endpoint | FrameTimingMetric, MemoryUsageMetric Max |
| openTransactionDetails | Home → cuộn tới Benchmark latest | Bấm giao dịch thật, thấy Transaction details + note kỳ vọng | Frame và memory |
| openBillSplit | Home → cuộn tới Bill split | Bấm mục thật, thấy Benchmark debtor từ DB | Frame và memory |
| vietQrGlobalMotionEnabled/Reduced | Ghi và đổi system animator duration scale 1/0, Home → Bill split → debtor → Configure VietQR | Mở dialog thật, thấy Choose a receiving bank, vuốt và đóng dialog, thấy nút quay lại. Khôi phục giá trị hệ thống trong finally | Frame và memory |

Home lấy Fireflies **không phải** màn nào cũng dùng. Source main cho thấy Fireflies ở VietQrConfigFullScreenDialog, hệ thống reduced-motion cũng tác động transition khác. Vì vậy hai test cuối đo **global motion on/off trên dialog có Fireflies**, không phải A/B cô lập particle. Không suy diễn chi phí riêng Fireflies từ phép đo đó; nếu muốn cô lập, bổ sung study test-only với switch riêng được review, không sửa production animation chỉ để có số.

MemoryUsageMetric báo RSS/heap sample (peak quan sát trong trace), không đồng nghĩa số lần allocation. Lấy raw Perfetto/system trace của lab, phân tích frame overrun API≥31 và memory theo tài liệu. Allocation count/native allocation cần profile riêng (ví dụ heapprofd được phép trên profileable lab, ghi sampling/config); nếu chưa có trace hợp lệ thì ghi NOT MEASURED. Không dùng heap size hoặc FPS trung bình thay số allocation/jank.

Không chèn `Thread.sleep`, delay giả hay tạo frame animation riêng. Điều kiện chờ là UI thật có timeout; timeout/failed iteration không được bỏ để làm đẹp thống kê. Các selector tiếng Anh phụ thuộc app; khi không khớp, chặn smoke và sửa selector dựa trên giao diện thật, không chỉ click tọa độ bất kỳ. Các gesture dùng tỷ lệ kích thước màn hình cố định cho mỗi thiết bị.

## 3. Build, phép thử và lưu chứng cứ

Trong checkout riêng sạch, JBR/JDK 21 theo cấu hình repo, SDK API 37 và thiết bị API 34+ đã được cho phép. Trước khi cắm thiết bị, kiểm tra package lab; **không** cài lên APK thường hay dùng khóa production.

```sh
./gradlew -Pnotepay.benchmark=true :app:assembleFullBenchmark :macrobenchmark:assembleFullBenchmark --max-workers=1
./gradlew -Pnotepay.benchmark=true :app:assemblePlayBenchmark :macrobenchmark:assemblePlayBenchmark --max-workers=1
```

Lần CI đầu [job 163785653165](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52904103426/job/163785653165) fail trước compile: test plugin cùng AGP đã trên classpath nhưng không được khai báo version ở root. Root dùng alias apply false đồng phiên bản giống app plugin; cần chứng minh [job 163786614987](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52904399054/job/163786614987) trên head `3223f76` đã pass Full compile (6m57s), APK manifest DUMP/offline/profileable non-debug + chữ ký debug sinh trên runner và cả bốn regular merged manifests. Đây chưa phải permission enforcement runtime.

Job riêng `Macrobenchmark lab pilot` trên PR chỉ compile Full, kiểm manifest APK và ký lab, cũng kiểm bốn merged manifest Full/Play Debug/Release không có fixture/profileable (không build/ký APK release). Trước merge, maintainer kiểm HEAD rồi gắn nhãn `benchmark-smoke` đúng PR #151 (chỉ event labeled, cùng repo + head test/91-macrobenchmark-lab + base main mới chạy, gỡ nhãn sau kết quả). Khi dùng workflow_dispatch sau khi workflow được tích hợp, chọn Full/Play, `smoke=true` chỉ để chạy API34 x86_64: actual caller-denial/seed và cold startup **một iteration**. Chỉ smoke emulator mới có `androidx.benchmark.suppressErrors=EMULATOR`; smoke fail nếu không có đủ 2 testcase thực thi, một sample TTID và TTFD, trace Perfetto khác rỗng. Chỉ ghi sự hiện diện sample và hash trace, không đăng số timing hay raw trace vào CI artifact. Không coi timing emulator là baseline. Không chạy matrix đo 30 iterations tự động trên PR; chi phí runner hạn chế.

Đo vật lý (không suppress benchmark errors; thiết bị lab trống, cố định model/API, ABI, refresh, nhiệt, pin, font scale/settings, seed date/timezone; chỉ cài package lab):

```sh
# Thay F và N/PRESET ở từng block. Xác minh tên task bằng Gradle tasks trước nếu AGP thay đổi.
F=Full
N=100
PRESET=warm_silk
./gradlew -Pnotepay.benchmark=true ":macrobenchmark:connected${F}BenchmarkAndroidTest" \
  -Pandroid.testInstrumentationRunnerArguments.notepay.fixtureCount="$N" \
  -Pandroid.testInstrumentationRunnerArguments.notepay.fixturePreset="$PRESET" \
  -Pandroid.testInstrumentationRunnerArguments.notepay.iterations=30
```

Dùng Full/Play, N=100/1000/10000, cùng preset và ngày; để so nền chạy cùng matrix với minimal_canvas; ba vòng paired baseline/candidate trên cùng thiết bị (xen thứ tự), giữ compilation mode `None` như code. Nếu target baseline không có harness/TTFD signal tương đương, chưa được so baseline; cherry-pick đúng harness-only vào branch baseline được duyệt và xác minh không đổi logic kinh doanh. Không tự kết luận benefit của ImmutableList, #80, hay Baseline Profile. Device phải sẵn sàng trước khi chạy; nếu bị nhiệt, pin, deadline, thiếu frame sample hoặc thiếu fixture thì lưu lý do và lặp, không nới lỗi.

AndroidX xuất JSON và Perfetto trace; tìm dưới `macrobenchmark/build/outputs/` sau connected test, kiểm execution count, per-test metric series, null/thiếu TTFD, frame percentiles, memory, trace count và thời gian. Không đếm repeated setup/warmup như measured iterations. Ghi metadata SHA/tree, APK hash, flavor, model/API/ABI/page size, refresh/thermal, preset, fixture count + date, compiler mode, từng mẫu cold/warm, p50/p95/p99 frame/overrun, memory và failed/missing. Allocation profiler riêng nếu được phép và loại sampling error. Giữ raw trace cục bộ trong lab synthetic, kiểm nội dung trước khi chia sẻ; không đưa raw logcat, screenshot, Perfetto hay thông tin thiết bị/tài khoản thật lên GitHub. Chỉ đính số liệu tổng hợp đã làm sạch. Nếu cần giữ raw trace lâu hơn, dùng chỗ lưu riêng được cấp quyền. Khôi phục animator setting sau test (code finally), đọc/xác nhận lại trước khi trả thiết bị; nếu test bị kill giữa chừng vẫn phải phục hồi thủ công về giá trị ghi ban đầu.

## 4. Trạng thái nghiệm thu

- Full compile/manifest/signing pass trên 3223f76 và trên head f05e3cf. [Smoke API34 run 52905514250](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52905514250/job/163790246965) thực thi 2 test, một fail: fixture test DUMP denial/shell seed hoàn tất, coldStartup không tìm thấy text label; không có TTID/TTFD/trace validation. Nhãn đã được gỡ. Thay selector bằng resource tag gắn Hero thật, có điều kiện dữ liệu fixture, và chỉ log các cờ UI đã biết khi timeout; không tự tăng timeout. Cần CI compile/smoke mới được duyệt trước khi gọi startup path pass. Actual allocation, trace/physical sample vẫn chưa chạy. Không báo số 0 cho thiếu metric.
- Sau compile mới quyết định smoke emulator. Smoke xác minh khả năng chạy harness và fixture, không có giá trị kết luận về hiệu năng.
- Để đóng #91 cần baseline và candidate đủ ba vòng, hai flavor, ba dataset và thiết bị thực theo #125, raw trace/metric hợp lệ, xác nhận hồi quy và giới hạn các phép so. Không phát hành APK pilot, không production credentials, không tự gộp.
- Rollback: bỏ cờ `notepay.benchmark`; bình thường build/test/release không tạo module/type fixture. Có thể revert riêng pilot. Chỉ gỡ các package **benchmark** trên thiết bị lab nếu đã xác minh đúng tên; không đụng app thường.

Nguồn chính thức: [Macrobenchmark setup](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview), [metrics](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics), [MemoryUsageMetric](https://developer.android.com/reference/kotlin/androidx/benchmark/macro/MemoryUsageMetric), [AGP built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin), [profileable](https://developer.android.com/guide/topics/manifest/profileable-element).
