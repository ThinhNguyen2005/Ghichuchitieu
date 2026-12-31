# ADR 001: Giữ Hilt và ranh giới trong module ứng dụng

- Trạng thái: Đã áp dụng.

## Bối cảnh
Full và Play dùng chung module `app` và hợp đồng domain. Framework, persistence và giao diện có vòng đời khác nhau; lớp tính toán nghiệp vụ không cần biết cách khởi tạo Android.

## Lựa chọn và lý do
Giữ constructor injection với Hilt tại biên Android; các binding map hợp đồng repository sang triển khai ở lớp dữ liệu. Hilt đã cung cấp graph cho ứng dụng, Compose ViewModel và WorkManager; thay bằng service locator hoặc thêm module Gradle chưa có lợi ích đã đo. Trong cùng module, giữ phụ thuộc đi từ trình bày đến hợp đồng domain; Room/Supabase nằm sau adapter, không đi thẳng từ composable.

## Hệ quả và bằng chứng
- [NotePayApp và HiltWorkerFactory](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/NotePayApp.kt#L24-L36), [binding repository](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/di/RepositoryModule.kt#L23-L45) và [ViewModel nhận repository/use case qua constructor](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/BillSplitViewModel.kt#L35-L44).
- Đổi graph cần kiểm tra biên dịch và khởi chạy của cả hai flavor, kể cả Worker nếu đổi wiring của WorkManager. [Gradle: Hilt, KSP, Hilt Work](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/build.gradle.kts#L297-L322); [CI build Full/Play](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/.github/workflows/android.yml#L132-L169).
- Các test repository có thể truyền fake qua constructor, như [DebtAndBillSplitAtomicityTest](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/test/java/com/notepay/data/repository/DebtAndBillSplitAtomicityTest.kt#L60-L105). Test này không xác nhận việc khởi tạo graph trên thiết bị.

- Ranh giới trên là định hướng, chưa được thực thi hoàn toàn: [CurrencyConverter](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/model/CurrencyConverter.kt#L1-L39) liên kết resource Android và [gọi MoneyFormatter](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/model/CurrencyConverter.kt#L180-L186); [AddTransactionUseCase](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/usecase/AddTransactionUseCase.kt#L29-L43) nhận trực tiếp notifier tại lớp platform, nơi [dùng Android Context](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/core/platform/notification/BudgetAlertNotifier.kt#L30-L41). Năm tệp domain còn import annotation Compose `Immutable`, ví dụ [AuthUser](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/model/AuthUser.kt#L1-L15). Đây là các ngoại lệ tại baseline, không phải lý do để mở rộng coupling. Chưa quyết định cách tách các ngoại lệ này.

## Khi nào xem xét lại?
Mở RFC nếu build graph bị lỗi khi nâng công cụ, thời gian build có số đo lặp lại và nút thắt nằm ở graph, hoặc ranh giới package không còn đủ. So sánh baseline với pilot Full/Play, khởi tạo WorkManager và cách hoàn tác. Tách module/thay DI chỉ là lựa chọn, chưa được duyệt.
