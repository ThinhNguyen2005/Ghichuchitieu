# Sao lưu và khôi phục dữ liệu

NotePay xuất bản sao lưu dạng JSON có phiên bản (`version`). Người dùng chọn nơi lưu và chọn file để nhập thông qua Android Storage Access Framework (SAF); ứng dụng chỉ nhận file JSON và giới hạn kích thước đọc là 20 MB.

## Dữ liệu được sao lưu (v3)

- Toàn bộ các bảng dữ liệu: ví, giao dịch, chia tiền, đăng ký định kỳ, sổ nợ và lịch sử trả nợ.
- Danh mục tùy chỉnh.
- Đầy đủ thống kê và khớp chính xác của thói quen phân loại (`notepay_category_habits`), phản hồi trợ lý chi tiêu.
- Cài đặt có thể chuyển giữa thiết bị: giao diện (chế độ sáng/tối, bảng màu, hình nền preset, làm mờ, ẩn số dư), ngôn ngữ, tiền tệ & định dạng số, hạn mức ngân sách tháng, cài đặt nhắc nhở/cảnh báo, và lựa chọn model AI (không cấp quyền gọi cloud).

Gemini API key, phiên đăng nhập, quyền bật Cloud AI/Smart Receipt AI/Auto Capture, danh sách ứng dụng ngân hàng được phép đọc, và đường dẫn ảnh nền cục bộ không được xuất hoặc thay đổi khi nhập. Bản cũ v1–v3 có các cờ đồng ý vẫn đọc được nhưng bỏ qua các cờ đó: file sao lưu không thể cấp hay thu hồi quyền trên thiết bị đích. Thiết bị mới và bản cập nhật từ phiên bản chưa xác nhận quyền cục bộ đều tắt các tính năng tùy chọn; bật lại từng tính năng theo nhu cầu trong Cài đặt. Không dùng cờ cũ kể cả true để tự cấp quyền, không xóa khóa API hay danh sách ngân hàng. Quyền đọc thông báo Android vẫn riêng biệt. Các trường portable vắng mặt vẫn giữ nguyên ở thiết bị đích.

## Quy trình khôi phục

1. Đọc file từ URI SAF và kiểm tra giới hạn kích thước.
2. Kiểm tra phiên bản và các trường bắt buộc trước khi ghi dữ liệu.
3. Trong một `RoomDatabase.withTransaction`, xóa theo thứ tự khóa ngoại rồi nhập ví, giao dịch, chia tiền và đăng ký. Nếu bất kỳ thao tác Room nào thất bại, Room rollback toàn bộ phần dữ liệu này.
4. Thay thế toàn bộ danh mục tùy chỉnh bằng danh sách trong file, không gộp với danh mục cũ.
5. Áp dụng các thiết lập có trong file sao lưu.

Vì danh mục tùy chỉnh và thiết lập được lưu trong SharedPreferences, chúng không thuộc transaction SQLite/Room. Dữ liệu Room vẫn được kiểm tra trước và khôi phục nguyên tố; danh mục được ghi một lần bằng `commit()` trước khi cập nhật bộ nhớ đệm.

## Lưu ý WAL

Không sao chép trực tiếp file SQLite khi ứng dụng đang dùng WAL: dữ liệu có thể còn ở các file `-wal` và `-shm`. Định dạng JSON của NotePay tránh phụ thuộc vào việc checkpoint file SQLite và phù hợp để chia sẻ qua SAF.
