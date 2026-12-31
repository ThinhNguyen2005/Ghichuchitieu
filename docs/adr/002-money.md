# ADR 002: Số tiền chính xác trong domain

- Trạng thái: Đã áp dụng ([#86](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/86), [PR #102](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/102)).

## Bối cảnh
Sổ giao dịch và chia hóa đơn phải giữ nguyên tổng. `Long.MAX_VALUE.toDouble()` bị làm tròn thành 2^63, nên kiểm tra biên bằng `Double` có thể bỏ sót tràn.

## Lựa chọn và lý do
Giữ `Money` bằng `Long` ở đơn vị lưu trữ nội bộ; theo quy ước hiện hành của NotePay, một major unit được biểu diễn bằng 100 minor units. Chỉ dùng số thực tại đầu vào/chuyển tỷ giá. Phép tính nguyên dùng phép toán chính xác; biên `Double` được chuyển sang `BigDecimal`, kiểm tra giá trị hữu hạn và giới hạn `Long`, làm tròn gần nhất với điểm giữa về phía dương vô cực rồi ép kiểu chính xác. Không dùng `Double` làm dữ liệu sổ, cũng không đổi toàn bộ storage sang decimal chỉ để xử lý vài phép tính ở biên.

## Hệ quả và bằng chứng
- [Phép toán và chia phần dư](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/money/Money.kt#L20-L69); [ràng buộc khi chuyển đổi](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/main/java/com/notepay/domain/money/Money.kt#L88-L115). Dùng `splitEvenly` khi cần giữ tổng; phép chia nguyên thông thường cắt phần dư.
- [MoneyTest](https://github.com/ThinhNguyen2005/Ghichuchitieu/blob/3b9bea5a037ee713d2081d812603836c0c438e11/app/src/test/java/com/notepay/domain/model/MoneyTest.kt#L27-L116) kiểm tra tràn, các biên lớn, NaN/Infinity, điểm giữa âm/dương và tổng sau khi chia. Đây là kiểm thử JVM, không phải kiểm thử toàn bộ import hay giao diện.

## Khi nào xem xét lại?
Khi thêm loại tiền cần độ chính xác khác, thay quy tắc làm tròn hoặc thay định dạng trao đổi/backup. RFC phải chỉ rõ đổi đơn vị ở đâu và đối chiếu tổng, tỷ giá, dữ liệu nâng cấp và khả năng đọc backup cũ.
