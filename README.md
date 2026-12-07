# MoGe 3D — ảnh 2D → mô hình 3D (Android)

- Model: MoGe-2 ViT-S (normal) bản ONNX, chạy bằng ONNX Runtime (CPU).
- Lần đầu bấm "Tạo 3D": app tự tải `model.onnx` (~141 MB) từ Hugging Face
  (Ruicheng/moge-2-vits-normal-onnx, dự phòng Heliosoph/moge-2-vits-normal-onnx), có resume.
- Chạy bằng Foreground Service + xin tắt tối ưu pin + notification tiến trình (có nút Huỷ).
- Xem 3D bằng OpenGL ES 3: 1 ngón xoay, chụm zoom, 2 ngón dời, chạm đúp đặt lại.
- Xuất PLY (có màu) hoặc OBJ.

## Build
GitHub Actions: push lên GitHub → tab Actions → tải artifact `MoGe3D-debug` (APK).
Hoặc local: `gradle assembleDebug` (Gradle 8.9, JDK 17).

## Lưu ý
Tên tensor input/output của file ONNX không được tài liệu hoá. Code tự dò (input đầu tiên NCHW,
output có "point" hoặc 3 kênh, "mask" nếu có). Nếu lỗi, thông báo sẽ in danh sách input/output.
Nếu kết quả méo/nhiễu, thử đổi `Config.NORMALIZE_IMAGENET = true`.
