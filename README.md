# Gemini Flow - DNT (v1.0.19)

Ứng dụng Android (Kotlin Native) điều phối tự động **3 đến 12 tài khoản AI web độc lập** với **Tự cân tải theo tốc độ thực tế**, **Tách nhỏ 10 vai kỹ sư**, và **Quorum 30 giây không chờ con lag**.

## Điểm mới ở v1.0.19
1. **Mở rộng tối đa 12 tài khoản AI độc lập (`TK 1`–`TK 12`):** 1 Manager + 1 Coder + tối đa **10 Chuyên gia chạy song song** với 10 vai kỹ sư đã được chẻ nhỏ không giẫm chân nhau, kèm nút `+ Thêm AI` / `- Bớt 1 AI`.
2. **Tự đo tốc độ & Cân tải thông minh (`Adaptive Load Balancer`):** App tự đo tốc độ phản hồi thực tế từng AI sau mỗi vòng; vòng sau các con nhanh nhất tự nhận mảng nặng + file đính kèm đầy đủ, còn con chậm nhất tự động được giảm tải nhẹ (ngữ cảnh gọn, tối đa 3 ý chính, không ép tải file nặng) để cả đội về đích đều nhau.
3. **Chốt chặn Quorum 30 giây (không bao giờ treo vì 1 con lag):** Khi đa số Chuyên gia đã trả lời xong, app chỉ đợi thêm tối đa 30 giây cho con chậm nhất rồi tự thu bản nháp hiện có chuyển thẳng về Manager tổng hợp.
