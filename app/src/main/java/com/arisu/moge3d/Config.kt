package com.arisu.moge3d

object Config {
    // Thử lần lượt: repo gốc của tác giả, rồi bản mirror (cùng file model.onnx ~141 MB)
    val MODEL_URLS = listOf(
        "https://huggingface.co/Ruicheng/moge-2-vits-normal-onnx/resolve/main/model.onnx",
        "https://huggingface.co/Heliosoph/moge-2-vits-normal-onnx/resolve/main/model.onnx"
    )
    const val MODEL_MIN_BYTES = 100_000_000L   // nhỏ hơn mức này coi như tải hỏng
    const val MODEL_APPROX_BYTES = 141_000_000L

    const val MAX_SIDE = 448        // cạnh dài khi suy luận (nếu model cho phép kích thước động)
    const val PATCH = 14            // DINOv2 patch size
    const val NORMALIZE_IMAGENET = false  // đổi true nếu model KHÔNG tự chuẩn hoá bên trong
    const val PANO_W = 640          // độ phân giải lưới ảnh 360° (rộng x rộng/2)
    const val EDGE_RTOL = 0.08f     // cắt mặt tam giác có chênh lệch độ sâu > 8% (viền vật thể)
}
