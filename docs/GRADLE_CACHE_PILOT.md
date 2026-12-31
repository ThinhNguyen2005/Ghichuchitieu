# Thử nghiệm cache build Android (#115)

**Chưa bật cache mới mặc định.** Dependency cache của `setup-gradle` trong Android CI không chứng minh Configuration Cache hay cache task output đã được bật hoặc có lợi. Hai cache này đo riêng, không thay CI/release hiện tại.

## Chạy và đọc kết quả

- GitHub Actions → **Gradle cache pilot** → Run workflow trên commit cần đo. Mỗi job giữ cùng máy runner/JBR 21, giới hạn heap trong `gradle.properties`, 2 worker, cùng biến thể debug (cấu hình Supabase/OAuth trống) và cùng Android SDK. So sánh **trong** từng job, không dùng chênh lệch giữa các runner Full/Play để kết luận.
- PR chỉ thay file của pilot mới chạy smoke (FullDebug, một vòng cache off/build-only, probe config nghiêm ngặt, đổi flavor/chữ ký thử). Smoke không thay thế phép đo đủ 3 vòng trên từng biến thể. Full pilot chạy theo yêu cầu, tối đa 180 phút/job; hai job độc lập có thể tính runner quota/phút CI. Không dùng remote cache/Build Scan/cache Actions cho phép đo.
- Chạy trên Linux bằng checkout sạch đã commit, JBR 21 và Android SDK API 37 + Android build-tools. Không có thay đổi trong checkout hiện có:

```sh
python3 -B .github/qa/test_notepay_gradle_cache.py
python3 -B .github/qa/notepay-gradle-cache.py --flavor Full --out /tmp/notepay-gradle-full
python3 -B .github/qa/notepay-gradle-cache.py --flavor Play --out /tmp/notepay-gradle-play
```

- Ghi commit, runner, JDK, SDK build-tools, heap, CPU/RAM, số lần chạy, từng mẫu và median, thời gian cấu hình/chạy task từ `--profile`, tổng thời gian và số hit. Số RAM là **đỉnh RSS lấy mẫu** cộng các tiến trình Java/AAPT cùng UID trên runner riêng, không phải đỉnh heap hay tổng RAM duy nhất (có thể cộng trùng các trang dùng chung, có thể bỏ qua một đỉnh ngắn). Chạy một phép đo mỗi máy; dừng các Java/AAPT khác khi đo local.
- Hai lần assemble thật đầu tiên tải dependency ngoài vùng tính giờ. Sau đó tất cả mẫu dùng `--offline --no-daemon --profile`. Số liệu phản ánh Gradle daemon một lần chạy, không đại diện Android Studio daemon chạy lâu.
- Mỗi vòng theo dõi **clean** (xoá cấu hình, build outputs, task cache; giữ dependency), **warm** (xoá outputs, giữ cache), **no-op** (giữ outputs), chỉnh padding một **Composable**, hoàn nguyên rồi thêm cột giả + tăng version **Room** trong bản sao để buộc KSP chạy lại. Cột và JSON thử phải xuất hiện trong APK. Dùng bốn chế độ: off, build only, config only và cả hai; không dùng chế độ bỏ qua lỗi Configuration Cache.
- Kiểm tra Full → Play → Full (hoặc ngược lại): tên gói, trạng thái reuse và nội dung APK của biến thể ban đầu. Kiểm tra bất hoạt cache khi đổi cấu hình ký debug bằng **khóa giả dùng một lần**, xác minh chứng thư mới và hoàn nguyên. Không chạy ký flavor release và không suy ra tính tương thích với ký production. Chỉ so payload APK (bỏ ZIP metadata và metadata chữ ký); chữ ký APK xác minh riêng bằng API `ApkVerifier` chính thức trong SDK `apksigner.jar` (đúng một signer, SHA-256 trên chứng thư; không phụ thuộc tên nhãn CLI thay đổi ở build-tools 37). Không tải APK, report Gradle thô, Gradle caches, khóa hay secrets lên Actions.
- Nếu môi trường, Gradle, reuse/invalidation hoặc so artifact không đạt, giữ báo cáo **NO-GO** cho cache liên quan. Không đánh đồng APK debug hợp lệ với test runtime, migration hay release. Không nới `--configuration-cache-problems` thành `warn` để qua. Chỉ đề xuất bật cache có lợi ổn định trong nhiều vòng/lần chạy và không tăng RAM đáng kể; nếu không đủ dữ liệu thì chưa đổi default.
- Tắt thử nghiệm bằng `--no-configuration-cache --no-build-cache`; bỏ workflow độc lập để ngừng chạy. Hoãn remote cache: chưa có kết quả local cho phép đánh giá chi phí/quyền truy cập, nhiễm cache và rủi ro dữ liệu.

Nguồn: [Gradle Configuration Cache](https://docs.gradle.org/current/userguide/configuration_cache.html), [Gradle Build Cache](https://docs.gradle.org/current/userguide/build_cache.html), [Gradle CLI](https://docs.gradle.org/current/userguide/command_line_interface.html), [Android build performance](https://developer.android.com/build/optimize-your-build) và [Android apksigner](https://developer.android.com/tools/apksigner).

## Smoke #137: chẩn đoán content mismatch trước khi bật cache

Run [52902976188](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52902976188) ở head `140a711` đã assemble Full/Play, xác minh chữ ký và thực hiện đủ các phép smoke n=1: Full warm off 123.74 s / build-cache 14.73 s; strict configuration no-op reused 6.98 s, configuration phase 0s; nhưng **NO-GO**: (1) đảo Compose edit về nguyên bản ở chế độ off vẫn ra APK payload khác, (2) Room model thay đổi ở chế độ build-cache khác payload uncached. Không thể kết luận đây là nondeterminism vô hại hay output stale khi chỉ có aggregate SHA. Không bật mặc định, không dùng số n=1 để chốt hiệu năng, không chạy full 3-repetition matrix trước khi rõ nguyên nhân.

Lần smoke tiếp theo giữ nguyên gate và mở chi tiết: SHA-256 APK file thô + SHA nội dung chuẩn hóa, danh sách entry khác SHA/size/CRC (chỉ loại signature metadata đã định nghĩa; ZIP timestamp/compression được ghi trong metadata để phân biệt packaging), SHA của actual source/build inputs, aggregate và diff các class files thực sự quan sát theo variant (không thấy thì null, không suy diễn), SHA/identity hash Room schema trong APK so với schema export và marker KSP. Phải kiểm tra đảo Room edit nữa; không chấp nhận schema thử còn sót. So sánh signing mutation bằng certificate và payload như cũ, source config đương nhiên khác đúng ở signing mutation. Không publish APK, secrets hay full entry inventory; chỉ diff có giới hạn.
