# ADR 004: UDF và quyền sở hữu state

- Trạng thái: Đã áp dụng theo hướng hiện hành; không ghi nhận các thay đổi đề xuất là đã xong.

## Bối cảnh
Luồng chia hóa đơn và chi tiết người nợ cần phân biệt dữ liệu đang xem, bản nháp, tiến trình lưu và phản hồi một lần. Chia file theo số dòng không tự giải quyết việc state bị mất hoặc được giữ sai vòng đời.

## Lựa chọn và lý do
- Dữ liệu nghiệp vụ đi từ repository/use case qua ViewModel, ra `StateFlow` và tới Compose; người dùng gửi thao tác qua callback theo chiều ngược lại. Composable giữ state hiển thị cục bộ, đọc state theo lifecycle; điều hướng dùng callback và phản hồi một lần dùng kênh feedback riêng.
- Giữ state giao diện ngắn hạn bằng `remember`, dữ liệu nhập cần giữ qua tái tạo ví dụ bằng `rememberSaveable` có phạm vi rõ. Điều đó không thay thế dữ liệu nghiệp vụ đã commit; việc gửi/ghi cần ranh giới riêng. Không chuyển toàn bộ state lên singleton hay lưu mọi thao tác vào Room.

## Hệ quả và bằng chứng
- [State và feedback BillSplit](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/BillSplitViewModel.kt#L35-L95); [BillSplitScreen thu state và lưu vài cờ UI](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/BillSplitScreen.kt#L105-L140); [state của wizard](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/sheet/BillSplitCreateSheet.kt#L146-L165).
- [DebtorDetail](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/detail/DebtorDetailScreen.kt#L67-L146) đọc chung ViewModel nhưng vẫn tự lọc, tính tổng và tạo payload QR tại màn. Nếu tách transform, giới hạn vào chỗ cần kiểm thử hoặc tái sử dụng và giữ UI tiếp tục điều hướng như cũ.
- [Compose test BillSplit](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/androidTest/java/com/notepay/feature/billsplit/BillSplitFlowUiTest.kt#L56-L108) kiểm tra chọn người trả và chia tiền. Không phải bằng chứng cho teardown/retry, process recreation hay quyền sở hữu state ở DebtorDetail.
- [#85](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/85): ở baseline, [sheet đóng ngay khi submit](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/BillSplitScreen.kt#L373-L390), [lưu chạy trong coroutine](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/feature/billsplit/main/BillSplitViewModel.kt#L97-L131), [ID sinh tự động, memo code chỉ có index không unique](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/data/local/entity/BillSplitEntity.kt#L19-L33). Khóa nhận diện lần gửi và giữ draft đến khi có kết quả lưu là đề xuất; không suy ra `memo_code` là khóa nghiệp vụ.

## Khi nào xem xét lại?
Theo [#96](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/96), trước khi dời ownership hoặc chia module UI, thử xoay màn hình, tái tạo process, lưu lỗi → retry đúng nội dung, feedback xảy ra đúng một lần và Back. Theo #85, thử hai submit đồng thời và hai khoản hợp lệ cùng tên bằng Room + ViewModel + UI. Chỉ chốt tách transform QR/nhóm dữ liệu nếu có lợi ích và hành vi được kiểm chứng.
