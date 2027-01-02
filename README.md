# Gemini Flow - DNT (v1.0.18)

Ứng dụng Android (Kotlin Native) điều phối tự động **3 đến 10 tài khoản AI web độc lập** (tách Cookie bằng `androidx.webkit` Multi-Profile) với **đường ống Turbo 3 chặng** và **Cây thư mục code thực tế 0-token**.

## Điểm mới ở v1.0.18
1. **Mở rộng quy mô lên tối đa 10 tài khoản AI độc lập (`TK 1`–`TK 10`):** Bấm `+ Thêm AI` (tối đa 10 con: 1 Manager + 1 Coder + tối đa 8 Chuyên gia chạy song song theo 8 vai kỹ sư riêng biệt) và nút `- Bớt 1 AI` giải phóng RAM tức thì khi cần.
2. **Đường ống Turbo 3 chặng (nhanh hơn ~25–30%/vòng):** Khi đã chốt Lộ trình N giai đoạn, hệ thống bỏ qua bước chờ Manager chia việc thừa ở các vòng thường — giao thẳng Giai đoạn + Tiêu chí nghiệm thu + File Diff cho toàn bộ Chuyên gia chạy song song, rồi Manager lọc tổng hợp 1 lần duy nhất giao Coder.
3. **Tự trích Cây thư mục thực tế từ file ZIP (0-token):** Đính kèm danh sách đường dẫn file thật vào prompt của Chuyên gia và Manager để đội AI gọi đích danh đúng file cần sửa, không đoán mò hay tạo file trùng.
