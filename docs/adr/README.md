# Quyết định kiến trúc NotePay (ADR)

[Kiến trúc hiện hành](../ARCHITECTURE.md) mô tả hệ thống; [AGENTS.md](../../AGENTS.md) quy định cách làm việc; [DESIGN.md](../../DESIGN.md) là chuẩn UI. ADR chỉ ghi quyết định dài hạn và lý do giữ hoặc thay đổi nó. Bộ hồ sơ này ghi nhận mã đã có trên `main` tại `3b9bea5`, không xác nhận thiết bị, backend đã triển khai hay vòng đời release.

| ADR | Trạng thái | Phạm vi |
| --- | --- | --- |
| [001](001-dependency-injection.md) | Đã áp dụng | Hilt và ranh giới trong một module ứng dụng |
| [002](002-money.md) | Đã áp dụng | Số tiền chính xác và quy tắc làm tròn |
| [003](003-local-first-data.md) | Đã áp dụng | Room, outbox Supabase và ranh giới dữ liệu |
| [004](004-ui-state.md) | Đã áp dụng | Luồng dữ liệu một chiều (UDF) và quyền sở hữu state |

Trạng thái ADR: **Đề xuất** chưa được duyệt; **Đã áp dụng** ghi lại quyết định đã có trên `main`; **Đã thay thế** trỏ tới ADR kế nhiệm. ADR đã áp dụng không có nghĩa mọi luồng tuân thủ hoàn toàn. Khoảng trống kiểm thử, hạn chế và đề xuất được ghi riêng trong từng ADR.

[RFC 164](RFC-164-debt-create-receipt.md) đề xuất lưu biên nhận tạo nợ trong Room để tránh ghi trùng khi khôi phục bản nháp. Phạm vi duyệt hiện tại chỉ gồm triển khai và kiểm thử.

## Khi nào cần RFC?

Cần RFC trước khi triển khai thay đổi có ảnh hưởng đến schema/hợp đồng dữ liệu, phân quyền, ranh giới module hoặc SDK thu thập dữ liệu. Ví dụ: migration Room/Supabase hoặc format backup không tương thích, thay đổi RLS hay quyền Android, tách module Gradle hoặc thay DI, thêm analytics/telemetry SDK hay đổi dữ liệu ra khỏi thiết bị. Sửa lỗi trong các hợp đồng hiện hữu không cần RFC riêng; vẫn cần bằng chứng theo [mẫu PR](../../.github/pull_request_template.md).

1. Mở issue/RFC với bối cảnh, vấn đề đo được, các lựa chọn (gồm giữ nguyên), ưu/nhược và phương án đề xuất. Nêu rõ phần không làm.
2. Ghi phạm vi ảnh hưởng: phiên bản nâng cấp, Full/Play, dữ liệu/đích nhận/quyền truy cập, offline, người dùng và luồng nghiệp vụ. Chọn tiêu chí nghiệm thu có thể quan sát.
3. Đề ra kiểm thử và cách triển khai/hoàn tác; nếu không thể đảo chiều migration, mô tả phương án sửa tiến hoặc khôi phục đã kiểm chứng. Dùng dữ liệu giả lập, không đưa dữ liệu tài chính thật hay bí mật vào RFC, log hoặc ảnh.
4. Chủ repo hoặc người được giao review xác nhận quyết định trong RFC trước khi triển khai. PR liên kết RFC và ADR; quyết định lâu dài dùng [mẫu ADR](000-template.md). Chỉ đánh dấu **Đã áp dụng** khi mã tương ứng đã vào `main`; nếu thay quyết định cũ, trỏ ADR cũ sang ADR mới.
