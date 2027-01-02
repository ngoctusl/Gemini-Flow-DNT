# Gemini Flow - DNT (v1.0.14)

Ứng dụng Android (Kotlin Native) điều phối tự động **3–5 tài khoản AI web độc lập** (tách Cookie bằng `androidx.webkit` Multi-Profile) theo kiến trúc **Tài khoản Tổng hợp → Đội Chuyên gia song song → Tổng hợp giao Lập trình → Soi Diff & Kiểm tra cú pháp tĩnh → Lặp đến khi hoàn tất**.

## Điểm mới ở v1.0.14
1. **Giữ nguyên mạch chat cũ cho cả 5 AI (chế độ Dự án CÓ SẴN):** Tự nhận diện các tài khoản đang mở link hội thoại cũ (`/app/<id>`, `/gem/...`, `/c/...`, `/chat/...`) để giữ nguyên mạch làm việc liền mạch, chỉ mở New Chat cho các ô đang trống; không tự reset ngữ cảnh Chuyên gia khi đang chạy tiếp dự án cũ.
2. **Nút Chép Log chẩn đoán 1 chạm & Gói full Log vào báo cáo `.md`:** Sao chép đầy đủ phiên bản app, đội hình, model/chế độ/URL từng AI và toàn bộ nhật ký chạy có mốc giờ để gửi kiểm tra lỗi tức thì.
3. **Thiết kế lại toàn bộ giao diện hiện đại, gọn mắt:** Thanh tiêu đề chuyển sắc Indigo, thẻ bo góc 16dp, ô nhập liệu bo tròn, nút chuyển chế độ dạng thanh trượt pill, bỏ chữ IN HOA chật chội, tối ưu thao tác 1 tay.
