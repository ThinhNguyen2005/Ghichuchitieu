# RFC 164 · Chống tạo trùng khoản nợ khi Android khôi phục bản nháp

**Đề xuất.** Ngày 31/12/2026, Codex PM, người được giao rà soát, đã xác nhận phương án để triển khai và kiểm thử CI trên #164. Chủ kho mã chưa phê duyệt phát hành. Áp dụng cho Full và Play, theo [#96](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/96), [#164](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/164), [ADR 003](003-local-first-data.md) và [ADR 004](004-ui-state.md).

## Vấn đề và lựa chọn

Tại `500722a`, [màn Sổ nợ](../../app/src/main/java/com/notepay/feature/debt/management/DebtManagementScreen.kt) giữ UUID của bản nháp qua `rememberSaveable`. [ViewModel](../../app/src/main/java/com/notepay/feature/debt/management/DebtViewModel.kt) chỉ giữ kết quả trong bộ nhớ. Nếu tiến trình dừng sau khi Room ghi xong nhưng trước khi màn hình đóng, bấm Lưu trên bản nháp vừa khôi phục có thể tạo khoản nợ và bút toán thứ hai. Đây là rủi ro từ mã nguồn, chưa có số liệu sự cố.

- Giữ nguyên hoặc ghi cờ vào DataStore tránh đổi schema nhưng không thể ghi cờ và nợ trong cùng transaction. Ghi cờ trước có thể chặn oan, ghi sau vẫn có thể tạo trùng.
- So khớp theo tên, số tiền và thời gian có thể gộp nhầm hai khoản hợp lệ. Khóa của giao dịch ví cũng không bao phủ nợ độc lập.
- **Đề xuất** lưu biên nhận trong Room theo [mẫu BillSplit](../../app/src/main/java/com/notepay/data/repository/BillSplitRepositoryImpl.kt). Chi phí là một dòng cho mỗi bản nháp đã lưu.

## Quy tắc ghi và thử lại

1. Giữ nguyên UUID khi thử lại hoặc khôi phục. Bản nháp mới có UUID mới. Cả hai nhánh tạo nợ dùng chung một transaction trong repository, giữ kiểm tra ví và quyền của [#177](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/177) tại `dd79979`.
2. Tra `debt_create_receipts` theo `draft_id` (khóa chính) trước mọi thao tác ghi. Lưu `debt_id` (có chỉ mục, FK tới `debts.id`, cho phép null) và `payload_hash`. Băm SHA-256 trên mảng có thứ tự cố định gồm UUID, tên, điện thoại, loại nợ, số tiền theo đơn vị nhỏ nhất, ví, hạn trả theo mili giây, ghi chú và lựa chọn đồng bộ. Dùng giá trị đã chuẩn hóa, phân biệt null, bỏ thời điểm tạo tự sinh và lời mô tả do ứng dụng dịch.
3. Chưa có biên nhận thì ghi nợ, bút toán và outbox nếu cần, cùng biên nhận. Xung đột khóa hoặc lỗi trước commit phải hoàn tác toàn bộ. Chỉ lần ghi mới được kích hoạt thông báo và lên lịch đồng bộ sau commit. Nếu tác vụ phụ gặp lỗi thông thường sau commit, vẫn trả ID đã lưu. [Worker định kỳ](../../app/src/main/java/com/notepay/worker/SharedWalletSyncWorker.kt) tiếp tục xử lý outbox khi có mạng. Lệnh hủy coroutine và lỗi nghiêm trọng vẫn truyền lên.
4. Cùng UUID và nội dung, nợ còn tồn tại thì trả ID cũ để đóng đúng bản nháp, không ghi lại hay chạy lại tác vụ phụ. Nội dung khác hoặc nợ đã bị xóa thì từ chối, giữ bản nháp để người dùng kiểm tra và chủ động mở bản mới.
5. Khi xóa nợ hoặc nhập backup thay thế, FK `ON DELETE SET NULL` giữ khóa đã dùng và cắt liên kết kể cả khi bản nhập dùng lại ID. Không xóa biên nhận khi UI xác nhận. Biên nhận chỉ nằm trên máy, không ghi log, xuất JSON hay gửi tới Supabase. Không thêm quyền, SDK hoặc yêu cầu mạng.

Phạm vi bảo vệ là cùng UUID trong cùng cơ sở dữ liệu. Không truy hồi các lần ghi trước nâng cấp, suy đoán bản nháp bị mất, chống trùng trên thiết bị khác, thay đổi luồng trả nợ hoặc bảo đảm hiển thị thông báo đúng một lần sau khi tiến trình dừng.

## Nghiệm thu và triển khai

- Room **14 → 15** chỉ thêm bảng và chỉ mục, xuất schema và đăng ký migration. [Bản thử nghiệm #165](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/165) dùng riêng số 15, chưa phát hành. **Phải rebase #165 lên schema mới và đổi migration sang phiên bản kế tiếp trước khi áp dụng.** Không mở DB thử nghiệm đó bằng bản này.
- Trên Full và Play, dùng dữ liệu giả để kiểm tra nâng cấp giữ nguyên sổ và outbox. Mở lại DB dạng tệp với ViewModel mới, thử lưu cùng UUID và gửi đồng thời. Kỳ vọng đúng một khoản nợ, tối đa một bút toán và một mục outbox, không lặp tác vụ phụ. Kiểm cả nợ độc lập, ví cá nhân và ví chung offline, đổi nội dung, hai UUID cùng nội dung, lỗi rồi thử lại, xóa và nhập backup dùng lại ID.
- Ghi riêng bằng chứng tái tạo tiến trình thật và mô phỏng mở lại DB. Trước phát hành, dừng triển khai nếu migration hoặc đối soát sai. Sau nâng cấp, sửa tiến bằng phiên bản mới giữ nguyên biên nhận. Không hạ schema, xóa DB hoặc dùng JSON để khôi phục biên nhận.
