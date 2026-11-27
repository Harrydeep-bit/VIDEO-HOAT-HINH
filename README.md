# Video Hoạt Hình

App Android biến video người thật thành video hoạt hình kiểu anime Nhật, chạy hoàn toàn trên điện thoại (không cần mạng, không tốn phí).

## Tải về

Vào mục **Releases** bên phải trang này, bấm bản mới nhất và tải `VideoHoatHinh.apk` về cài.

## Cách dùng

1. Bấm **Chọn video** (hoặc từ Thư viện ảnh bấm Chia sẻ → Video Hoạt Hình).
2. Chọn kiểu vẽ, độ nét, số hình mỗi giây.
3. Bấm **Xem thử 1 khung hình** để xem trước và biết khoảng bao lâu sẽ xong.
4. Bấm **Chuyển sang anime**, để máy sáng màn hình đến khi xong.
5. Video mới nằm trong thư mục `Movies/VideoHoatHinh`, giữ nguyên tiếng gốc.

## Kiểu vẽ

- **Giữ nét mặt giống người thật**: mô hình AnimeGANv2 `face_paint_512_v2`.
- **Màu tranh anime rực rỡ**: mô hình AnimeGANv2 `paprika`.

Mô hình lấy từ [bryandlee/animegan2-pytorch](https://github.com/bryandlee/animegan2-pytorch) (giấy phép MIT), chuyển sang ONNX và chạy bằng ONNX Runtime.
