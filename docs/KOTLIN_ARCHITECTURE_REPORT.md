# Báo cáo ranh giới Kotlin (pilot #120)

Pilot kiểm kê phụ thuộc Kotlin trên PR, **chỉ báo cáo**, không tăng ngưỡng, không thay formatter, không đổi quy tắc Detekt hoặc code ứng dụng. Android CI vẫn chạy riêng như trước.

## Hiện trạng trên main

Snapshot kiểm kê lại: [`5a85860`](https://github.com/ThinhNguyen2005/Ghichuchitieu/tree/5a8586076adf8f7e5fe12601ab22bb98f8ae9863), **385/385 tệp Kotlin production** theo Git tree, đối chiếu SHA-1 blob từng tệp (`main`: 368, `full`: 13, `play`: 4). Các kết quả cũ ở `3b9bea5` không đổi: thay đổi ứng dụng #141 tại `c25fe9c` không thêm/bớt vị trí tham chiếu. Đây là số vị trí tham chiếu, không phải số lỗi runtime hay kết luận toàn bộ kiến trúc đã đạt.

| Quy tắc | Cần rà | Ngoại lệ đã ghi | Ghi chú |
| --- | ---: | ---: | --- |
| `DomainUiDependency` | 1 | 5 | [CurrencyConverter dùng MoneyFormatter](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/5a8586076adf8f7e5fe12601ab22bb98f8ae9863/app/src/main/java/com/notepay/domain/model/CurrencyConverter.kt#L4); năm vị trí dùng `@Immutable` có giới hạn quyền và ngày rà lại. Đối chiếu #122 (quyết định HOLD cho pilot tách module), không dùng báo cáo này để đảo ngược ADR. |
| `ComposeDaoReference` | 0 | 0 | Không thấy tham chiếu DAO/Room trực tiếp trong tệp có annotation Compose nhận diện được; không chứng minh mọi luồng gián tiếp đều không gọi DAO. |
| `GlobalScopeReference` | 0 | 0 | Không thấy phụ thuộc tường minh vào `kotlinx.coroutines.GlobalScope` theo phạm vi kiểm tra. |
| `CrossFeatureReference` | 29 | 9 | 38 vị trí trên 19 hướng phụ thuộc. Ví dụ `CategoryAvatar` và `AmountParser` được tái sử dụng xuyên feature; nên rà chủ sở hữu API ở #94/#96, không tách máy móc. Các điểm ghép route và móc giao diện Full/Play có ngoại lệ tường minh. |

### Đối chứng và ngoại lệ

- Đếm import tường minh độc lập bằng dòng `package`/`import` trên snapshot đầy đủ: 44/44 vị trí giống báo cáo, trong đó 6 từ domain và 38 xuyên feature. Cả 30 candidate đều có ít nhất một tham chiếu mang tên symbol ngoài dòng import; không suy ra vi phạm nghiệp vụ từ việc đó. Không tìm thấy wildcard import của namespace NotePay hoặc `kotlinx.coroutines`; nhóm wildcard hiện có là Compose. Đây không phải phân giải symbol.
- Năm ngoại lệ `Immutable` đều có annotation thật trong tệp. Tám ngoại lệ điều hướng trong `UtilitiesNavigation` được dùng tại các route tương ứng; `autoCaptureSettingsItem` trong `NotificationSettingsScreen` có khai báo khác nhau ở Full (render) và Play (no-op). 14/14 ngoại lệ khớp, không có ngoại lệ hết hạn hoặc không dùng. Tắt riêng ngoại lệ trong bản audit phải hiện cả 44 vị trí làm candidate, không xóa phát hiện.
- `CurrencyConverter` gọi `MoneyFormatter.format(Money(amountCents))`; đây là coupling đã biết, không phải lỗi tính toán được chứng minh. Các import xuyên feature còn lại gồm component, state, viewmodel, parser và helper; ưu tiên xem trách nhiệm/API/nơi sở hữu ở #94/#96. Chưa xác định lỗi P1 runtime mới chỉ từ inventory.

## Tín hiệu và giới hạn

- Nhận diện import trực tiếp (kể cả alias) và đường dẫn tường minh trong code; bỏ comment, literal và nội suy chuỗi. Phân loại domain/feature theo khai báo package, không theo tên file.
- `DomainUiDependency`: domain tham chiếu `android.*`, AndroidX Activity/Compose/Fragment/Lifecycle, UI/feature hoặc core design system/navigation của app. `CrossFeatureReference`: một package `com.notepay.feature.<tên>` tham chiếu feature top-level khác; dùng chung core không bị báo.
- `ComposeDaoReference`: tệp chứa annotation Compose (import thường, alias hoặc tên đầy đủ) và tham chiếu `data.local.dao`, `NotePayDatabase` hoặc `RoomDatabase`. Đây là **phụ thuộc tệp để rà**, không kết luận composable nào gọi DAO nếu tệp còn chứa lớp/helper khác.
- `GlobalScopeReference`: import hoặc tên tường minh của `kotlinx.coroutines.GlobalScope`; với wildcard của `kotlinx.coroutines` cũng báo vị trí có tên `GlobalScope`. Kết quả wildcard cần xem lại nếu có tên bị che. Scope tự quản lý không bị báo.
- Không phân giải type, call graph, wildcard tổng quát, truy cập gián tiếp qua helper/DI hay typealias khai báo ở tệp khác. Không quét test, generated source hay Java. Không tự sửa/xóa code; đọc vị trí rồi xác định đúng trách nhiệm.
- Đã cân nhắc [Detekt ForbiddenImport](https://detekt.dev/docs/2.0.0-alpha.6/rules/style/#forbiddenimport) và [GlobalCoroutineUsage](https://detekt.dev/docs/2.0.0-alpha.6/rules/coroutines/#globalcoroutineusage) theo phiên bản repo. Hai quy tắc đó hữu ích nhưng không tự biểu diễn quan hệ giữa feature nguồn/đích và ngoại lệ theo tệp. Pilot dùng thư viện chuẩn Python sẵn trên runner, không thêm Konsist, dependency Kotlin hay lượt build Gradle. Giữ Detekt làm kiểm thử tĩnh bắt buộc hiện hữu. Nếu cần gate semantic, thử Detekt AST/type resolution và so kết quả trước.

## Chạy và đọc kết quả

```bash
python3 -B -m unittest discover -s scripts -p test_report_architecture.py -v
python3 scripts/report_architecture.py --json-out architecture-report.json
```

Workflow độc lập `Kotlin Architecture Report` chạy fixture và kiểm kê trên commit checkout của PR, in vị trí `file:line`, tóm tắt 4 quy tắc và tải TXT/JSON làm artifact. JSON có Git SHA checkout, số tệp từng source set, lý do và ngày rà ngoại lệ, không nhúng nội dung nguồn. Ghi thời gian riêng cho fixture, scan và tổng lệnh; không lẫn với build Android. Ở pilot đầu, [job GitHub Actions thực tế](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52898160868/job/163766195940) trên merge tree `1f8a2aa`: 11/11 fixture, 385 tệp, fixture wall time **0,100 s** + report wall time **0,364 s** (scan 321,6 ms), artifact được tải lên thành công. 0,464 s là tổng hai lệnh, không phải tổng thời gian chờ CI. Local refresh hiện tại: 13/13 fixture, scan 255,3 ms một lượt; không suy ra cải thiện tốc độ. CI mới phải ghi thời gian trên merge candidate mới.

`config/architecture/exceptions.json` chỉ chấp nhận ngoại lệ theo đúng rule + tệp + symbol; thêm ngoại lệ cần lý do và ngày rà lại. Schema từ chối đường dẫn ngoài production, wildcard hoặc danh sách symbol rỗng. Ngoại lệ hết hạn xuất `review-due`; ngoại lệ không còn khớp xuất `unused_exceptions`. Candidate, ngoại lệ và hết hạn đều **không làm CI thất bại**; lệnh chỉ lỗi nếu công cụ, fixture hoặc đầu vào bị hỏng. Không dùng wildcard để loại cả feature.

Trước khi thêm gate: thử trên nhiều PR thực, phân loại false positive và trường hợp không bắt được, chốt baseline đã duyệt, chỉ chặn tình huống mới có bằng chứng tin cậy, đưa ngoại lệ vào review. Pilot này không bật gate. Rollback: revert PR để bỏ workflow/script/ngoại lệ, không chạm mã ứng dụng.
