# Build APK theo chi nhánh

Ba bản dùng chung API key `TELESALES_API_KEY` và cấu hình ký release hiện tại.
Mỗi bản có application ID riêng nên cài song song được trên một máy:

- Quốc Tế: `com.nhakhoaquangninh.telesales`
- Quảng Ninh: `com.nhakhoaquangninh.telesales.quangninh` (từ bản 2.4)
- TP.HCM: `com.nhakhoaquangninh.telesales.tphcm`

| Chi nhánh | Variant release | Base URL |
| --- | --- | --- |
| Quốc Tế (hiện tại) | `quocTeRelease` | `https://quanly.thanhtoannoibo.com/api/mobile/` |
| TP.HCM | `tpHcmRelease` | `https://quanlytphcm.thanhtoannoibo.com/api/mobile/` |
| Quảng Ninh | `quangNinhRelease` | `https://quanly.nhakhoaquangninh.vn/api/mobile/` |

Flavors được khai báo đồng bộ trong `app/build.gradle.kts` và
`data/build.gradle.kts`. Module `data` sinh `BuildConfig.BASE_URL` theo flavor;
Retrofit dùng giá trị này cho toàn bộ API xác thực và upload.

## Chọn bản trong Android Studio

Icon được chọn tự động theo flavor: `quangNinhDebug` và `quangNinhRelease`
dùng biểu tượng răng màu cam trên nền trắng, đã bỏ chữ “Nha Khoa Việt Mỹ”.
Tài nguyên riêng nằm tại `app/src/quangNinh/res/`; bản Quốc Tế dùng icon hiện có.
Ảnh icon cửa hàng 512 × 512 px của Quảng Ninh nằm tại
`app/src/quangNinh/ic_launcher-playstore.png`.

1. Sau khi thay đổi Gradle, thực hiện Sync Project with Gradle Files.
2. Chọn Build > Generate Signed Bundle / APK > APK và module `app`.
3. Chọn keystore release hiện tại.
4. Chọn `quocTeRelease` hoặc `quangNinhRelease` ở bước chọn build variant.
5. Build APK và lấy file trong thư mục output của chi nhánh đã chọn.

Để chạy debug, chọn `quocTeDebug` hoặc `quangNinhDebug` trong cửa sổ Build Variants.

## Build bằng PowerShell

Chạy từ thư mục gốc dự án, khi đã có API key và cấu hình ký release:

```powershell
# Chi nhánh hiện tại
.\gradlew.bat :app:assembleQuocTeRelease

# Chi nhánh Quảng Ninh
.\gradlew.bat :app:assembleQuangNinhRelease

# Chi nhánh TP.HCM
.\gradlew.bat :app:assembleTpHcmRelease
```

Thư mục output tương ứng:

- `app/build/outputs/apk/quocTe/release/`
- `app/build/outputs/apk/quangNinh/release/`
- `app/build/outputs/apk/tpHcm/release/`

Tiền tố tên APK là `NK_Telesales`; flavor và build type phân biệt hai bản.
Lệnh `:app:assembleRelease` sẽ build tất cả flavors release; dùng lệnh cụ thể
ở trên khi chỉ cần một chi nhánh. Thiếu `TELESALES_API_KEY` sẽ chặn build release
của cả hai chi nhánh.

## Cài đặt và chuyển chi nhánh

- Ba bản cài đồng thời được, dữ liệu và phiên đăng nhập tách riêng. Mỗi app đều
  theo dõi mọi cuộc gọi trên máy, nên chỉ bật giám sát ở một app tại một thời điểm;
  nếu không, cùng một cuộc gọi có thể được gửi lên server của nhiều chi nhánh.
- Cập nhật cùng chi nhánh giữ nguyên dữ liệu ứng dụng, với điều kiện APK cùng
  application ID, cùng chứng chỉ và đáp ứng quy tắc versionCode của Android.
- Máy đang dùng bản Quảng Ninh cũ hơn 2.4 không cập nhật đè được vì application ID
  đã đổi. Đồng bộ hết dữ liệu, gỡ app cũ, cài bản mới, rồi đăng nhập và cấp quyền lại.
  Gỡ app sẽ xóa phiên đăng nhập, cache và hàng đợi cục bộ; không thực hiện khi còn
  bản ghi chưa đồng bộ cần giữ.
- Không cài bản Quốc Tế lên máy còn app Quảng Ninh cũ: hai bản này trùng application
  ID nên Quốc Tế sẽ cài đè và giữ lại phiên, dữ liệu của Quảng Ninh.

## Trạng thái xác minh

Ngày 13/10/2026, đã build thành công cả hai variants release phiên bản `2.1.2`
/ versionCode `14`; lintVital đã qua. Hai APK có chữ ký hợp lệ, cùng chứng chỉ.
Đối chiếu tài nguyên trong APK xác nhận Quảng Ninh dùng đủ 15 ảnh launcher riêng,
Quốc Tế dùng đủ 15 ảnh launcher cũ. Chưa chạy unit/integration test hoặc thử launcher
trên thiết bị thật.

Ngày 12/10/2026, theo yêu cầu người dùng, đã build thành công cả hai variants
release; lintVital trong luồng assemble đã qua. Đã kiểm tra chữ ký APK hợp lệ,
cùng application ID và chứng chỉ ký bản release cũ; BuildConfig sinh đúng base URL
cho từng chi nhánh. Hai APK có versionName `2.1.1` / versionCode `13`.
Chưa chạy unit test hoặc integration test; chưa xác minh OTP/upload trên thiết bị
thật hoặc server mới.
