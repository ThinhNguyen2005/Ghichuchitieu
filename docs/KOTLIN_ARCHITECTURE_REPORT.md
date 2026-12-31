# Báo cáo ranh giới Kotlin (pilot #120)

Pilot kiểm kê phụ thuộc Kotlin trên PR, **chỉ báo cáo**. Không tăng ngưỡng, không chạy formatter, không đổi code ứng dụng, Detekt, workflow Android hoặc quy trình phát hành.

## Hiện trạng trên main

Snapshot mới: [`8eb30bdd`](https://github.com/ThinhNguyen2005/Ghichuchitieu/tree/8eb30bddf59312b4bfb5b321015f4f98fd192028), tree `d4ca598c`. Đối chiếu độc lập **402/402 tệp Kotlin production** với Git blob SHA-1 (`main`: 384, `full`: 14, `play`: 4). Phiên bản scanner cũ thấy 44 vị trí; mở rộng phạm vi tường minh nhận diện thêm đúng một vị trí resource Android hiện có. Kết quả không phải số lỗi runtime hay kết luận toàn bộ kiến trúc đạt.

| Quy tắc | Cần rà | Ngoại lệ đã ghi | Ghi chú |
| --- | ---: | ---: | --- |
| `DomainUiDependency` | 2 | 5 | [CurrencyConverter.kt:3–4](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/8eb30bddf59312b4bfb5b321015f4f98fd192028/app/src/main/java/com/notepay/domain/model/CurrencyConverter.kt#L3-L4) lấy resource `R.string` và gọi `MoneyFormatter`; năm vị trí `@Immutable` là ngoại lệ có ngày rà lại. |
| `ComposeDaoReference` | 0 | 0 | Không thấy phụ thuộc DAO/Room trực tiếp trong tệp có annotation Compose nhận diện được. |
| `GlobalScopeReference` | 0 | 0 | Không thấy phụ thuộc tường minh theo phạm vi scanner, không phải chứng minh mọi coroutine được quản lý đúng vòng đời. |
| `CrossFeatureReference` | 29 | 9 | 38 vị trí; cần rà API/nơi sở hữu, không coi mọi tái sử dụng là lỗi. |

Không có ngoại lệ hết hạn hoặc không dùng tại snapshot này. Bỏ riêng ngoại lệ trong audit sẽ hiện 45 vị trí cần rà; ngoại lệ không xóa phát hiện. Kiểm kê import tường minh và sử dụng thực tế của đợt trước ở `5a85860` vẫn là chứng cứ lịch sử, không thay thế kiểm kê 402 tệp hiện tại.

### Đối chứng nguồn thật và giới hạn

Audit chạy scanner trên **nội dung Git chính xác** của `8eb30bdd`, sau đó tạo biến thể thử nghiệm trong bộ nhớ, không sửa Kotlin của repo. Các thử nghiệm này kiểm tra hành vi scanner, không phải build/thiết bị.

| Đối chứng | Kết quả |
| --- | --- |
| `domain/money/Money.kt` thực tế; thêm import alias `android.view.View` | Gốc không báo, biến thể báo đúng import dòng 2. |
| `HomeScreen.kt` thực tế; thêm import alias `TransactionDao` | Gốc không báo DAO, biến thể báo đúng dòng 2. |
| `HomeScreen.kt` + `androidx.room.Room`; + wildcard `data.local.*` và dùng `NotePayDatabase` | Scanner cũ bỏ sót cả hai; bản mới báo import Room ở dòng 2, tham chiếu NotePayDatabase ở dòng 733 của biến thể. |
| `data/local/dao/TransactionDao.kt` thực tế | Không báo Compose DAO vì đây không phải tệp Compose. |
| `ReminderScheduler.kt` + tham chiếu tường minh `kotlinx.coroutines.GlobalScope.launch` | Báo đúng dòng 113 của biến thể. Nội dung tương tự trong comment/literal không báo. |
| `HomeScreen.kt` + alias từ feature debt | Báo import mới dòng 2; giữ hai tham chiếu auth hiện có, không nhầm với tái sử dụng trong cùng feature. |

**Giới hạn đã tái hiện:** tham chiếu `kotlinx.coroutines.GlobalScope.launch` bên trong biểu thức nội suy chuỗi `${...}` bị bỏ qua bởi bước che literal. Đây là code có thể chạy, không được coi là an toàn. Không bật gate dựa trên scanner này. Việc xử lý Kotlin AST/type resolution (bao gồm nội suy, typealias, wildcard bị che tên và call site thực tế) cần đánh giá với Detekt/Kotlin compiler trước khi nâng quy tắc thành điều kiện chặn.

Ngoại lệ route/variant vẫn hợp lý: [UtilitiesNavigation.kt:12–19](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/8eb30bddf59312b4bfb5b321015f4f98fd192028/app/src/main/java/com/notepay/feature/utilities/UtilitiesNavigation.kt#L12-L19) nhập 8 destination để ghép route; `NotificationSettingsScreen` dùng hook Full/Play. Các candidate khác như [HomeScreen.kt:87–88,123](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/8eb30bddf59312b4bfb5b321015f4f98fd192028/app/src/main/java/com/notepay/feature/home/HomeScreen.kt#L87-L88) dùng AuthViewModel và AccountDetailsBottomSheet; đó là coupling thực, chưa chứng minh lỗi runtime. `CategoryAvatar` và `AmountParser` tái sử dụng xuyên feature là ứng viên xem trách nhiệm/API ở #94/#96, không tự thêm ngoại lệ hàng loạt.

## Tín hiệu và giới hạn

- Nhận diện import trực tiếp (kể cả alias) và đường dẫn tường minh trong code; bỏ comment, literal và nội suy chuỗi. Phân loại domain/feature theo khai báo package. `DomainUiDependency` bao gồm Android, AndroidX Activity/Compose/Fragment/Lifecycle, `com.notepay.R`, UI/feature hoặc core design system/navigation.
- `ComposeDaoReference`: tệp có annotation Compose nhận diện được, tham chiếu DAO, NotePayDatabase hoặc namespace Room (kể cả factory/extension). Với wildcard `data.local.*`, chỉ báo tên tường minh `NotePayDatabase` ở vị trí dùng. Đây là **phụ thuộc cấp tệp**, không kết luận composable nào truy cập DAO nếu tệp có helper khác. Wildcard và shadowed identifier là ứng viên rà, chưa phân giải kiểu.
- `GlobalScopeReference`: import hoặc tên tường minh `kotlinx.coroutines.GlobalScope`; với wildcard coroutine cũng báo vị trí có tên GlobalScope. Scope cấu trúc không bị báo.
- Không phân giải type, call graph, wildcard tổng quát, truy cập gián tiếp qua helper/DI, typealias khai báo tệp khác hay mọi code nội suy. Không quét test/generated source/Java.
- Đã cân nhắc Detekt ForbiddenImport và GlobalCoroutineUsage theo phiên bản repo; thí điểm AST/type resolution khi cần trước khi áp gate semantic. Không thêm Konsist, dependency Kotlin hoặc lượt build Gradle. #122 HOLD giữ nguyên.

## Chạy và đọc kết quả

```bash
python3 -B -m unittest discover -s scripts -p test_report_architecture.py -v
python3 scripts/report_architecture.py --source-revision "$(git rev-parse HEAD)" --verify-source-tree --json-out architecture-report.json
```

Workflow độc lập chạy fixture và kiểm kê trên commit checkout của PR. `--verify-source-tree` đối chiếu HEAD, tập tệp Kotlin production và Git blob từng tệp (từ chối tệp thiếu/thừa/bị sửa hoặc entry không phải file thường). JSON ghi `source_integrity: git-blob-verified` chỉ khi kiểm tra thành công. Khi chạy từ thư mục không kiểm chứng Git, JSON ghi `working-tree-unverified`; SHA nhãn không đồng nghĩa chứng cứ. Input hỏng từ chối, nhưng candidate/ngoại lệ hết hạn không chặn CI. Workflow chỉ tải TXT/JSON do scanner tạo, file/dòng/reference/lý do ngoại lệ và SHA; không đính nguồn, raw log, dữ liệu tài chính hoặc credential. Checkout/upload-artifact ghim cùng commit đã duyệt ở workflow supply-chain/release. Workflow Android #134 giữ nguyên.

Chi phí lịch sử: [CI pilot](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52898160868/job/163766195940) trên merge tree `1f8a2aa`: 11/11 fixture, 385 tệp, fixture wall 0,100 s + report wall 0,364 s (scan 321,6 ms; artifact tải thành công). [CI refresh 52906937092](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52906937092/job/163794884829): exact merge checkout `618308cc`, **13/13**, fixture wall 0,151 s, report wall 0,469 s (scan 420,0 ms), 385 tệp, 44 vị trí. Artifact 18305713559 đã đối chiếu ZIP SHA-256 `a4f9e479070b6cea6d3a9487c73544097e8a5f5b08e87f9521dc6ccf41c89304`, CRC sạch, chỉ hai file TXT/JSON, revision đúng. Đây là evidence cũ. Bản mới có 17 fixture; local read-only chạy **14/14 fixture không cần ghi file**, ba fixture thao tác thư mục tạm/Git sẽ chạy trên runner. Đối chứng nguồn main mới chạy scanner một lượt trong bộ nhớ ~172 ms sau khi đọc và xác minh Git blobs; không kết luận hiệu năng CI. Đã chạy source-integrity trên checkout thực `8ff902d7`: 401 tệp git-blob-verified; SHA sai bị từ chối. CI mới phải thực thi đầy đủ 17/17, source integrity exact candidate, ghi fixture/report wall time và kiểm tra artifact TXT/JSON; không gọi số đo local là kết quả CI.

`config/architecture/exceptions.json` chỉ chấp nhận ngoại lệ đúng rule + tệp + symbol, có lý do/ngày rà lại; từ chối đường dẫn ngoài production, wildcard hoặc danh sách rỗng. Ngoại lệ hết hạn xuất `review-due`, không dùng xuất `unused_exceptions`. Không mở rộng ngoại lệ để che candidate mới.

## Lộ trình và tiêu chí #120

1. Baseline và ngoại lệ hiện hữu có thể kiểm chứng bằng Git blob; CI chính xác và artifact vẫn chờ kết quả mới.
2. Chạy pilot trên nhiều PR thực; rà candidate, false positive và false negative đã biết, nhất là file chứa helper, wildcard shadowing và nội suy. So với Detekt AST/type resolution, kiểm tra ca dương/âm và định vị call site.
3. Chỉ sau khi chủ dự án duyệt baseline và tín hiệu đáng tin mới đề xuất gate với **vi phạm mới** (ưu tiên GlobalScope trực tiếp và DAO truy cập thật), không chặn nợ cũ hoặc reuse đúng, không tự coi số 0 là bằng chứng hoàn hảo. Gate phải từ chối đầu vào/mốc so sánh không kiểm chứng, có ngoại lệ hẹp và ngày rà lại. Giai đoạn này không bật gate, chưa chốt #120 thành kiểm toán production toàn diện.
4. Nếu cần xử lý coupling CurrencyConverter, tách resource mapping/formatter khỏi core phép tính khi quyết định #122 cho phép; giữ test tiền tệ và UI tương thích. Không viết lại kiến trúc từ kết quả lexical. Đo bằng wall time thật và tránh formatter toàn repo.

Rollback: revert năm file báo cáo, không chạm mã ứng dụng.
