# Gemini Flow - DNT (v1.0.22)

Ứng dụng Android (Kotlin Native) điều phối tự động **3 đến 12 tài khoản AI web độc lập** — đầy đủ năng lực từ tự lên ý tưởng xây app mới cho người không rành tin học đến **tự quét lỗi ngầm Web API 0-token** cho dự án sẵn có.

## Điểm mới ở v1.0.22
1. **Bộ Quét Lỗi Ngầm & Điểm nóng Web API cục bộ (0-token):** Tự động quét toàn bộ mã nguồn trong file `.zip` ngay từ Vòng 1 (ưu tiên các file `api/service/bridge/network/sync`) để bóc tách mọi dòng code có nguy cơ nuốt lỗi `catch`, giới hạn phân trang (`limit=`), gọi API/Cookie/CSRF, parse JSON hoặc gán cứng tham số thành file `api_audit_vong_X.txt` gửi thẳng cho đội Chuyên gia QA soi.
2. **Cấy "Hộp đen báo lỗi Web API" bắt buộc:** Ép Coder không bao giờ nuốt lỗi `catch` im lặng trả danh sách rỗng — luôn ghi rõ tên API + mã lỗi HTTP để dễ truy vết ngay cả khi máy chủ web thay đổi cấu trúc.
