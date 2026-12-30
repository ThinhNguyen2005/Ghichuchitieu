# Thông báo bên thứ ba, nguồn gốc tham khảo và rà soát giấy phép

Tài liệu này ghi nhận kết quả rà soát nguồn gốc mã nguồn, mẫu thiết kế (design pattern), dependency và nghĩa vụ `LICENSE`/`NOTICE` cho **NotePay** (`ThinhNguyen2005/Ghichuchitieu`), phục vụ Issue [#97](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/97) (phát hiện F15).

> **Lưu ý:** Tài liệu này là bản kiểm tra kỹ thuật nội bộ, **không phải tư vấn pháp lý**. Mọi URL, commit SHA, giấy phép và tệp `NOTICE` dưới đây đều được kiểm chứng trực tiếp qua GitHub API / raw content vào ngày **2026-12-30**. Những nguồn không truy cập được hoặc không tìm thấy bản gốc công khai được ghi rõ là **`Chưa xác minh`**.

---

## Phạm vi đối chiếu

- **Nhánh nền đã kiểm tra:** `origin/main` tại commit `5d628a9` (`ci(android): execute Full/Play instrumentation tests on API 34 emulator (#88) (#104)`).
- **PR #77 (đã merge vào `main` tại `9da225d`):** Wave-1 design system primitives (`AppSurfaceCard.kt`, `PrimaryActionButton.kt`, `SeasonalAccent.kt`, `AmbientMotionState.kt`, tách `AnimatedStreakBadge.kt`).
- **PR #79 (đã merge vào `main` tại `5581931` / `15d7cdd`):** Wave-2 thay thế màu hex / `RoundedCornerShape` tĩnh và chuyển các card Tier-1 sang `AppSurfaceCard`.
- **PR #80 (đang mở — read-only, chưa merge):** nhánh `refactor/design-system-wave3` tại commit `3c7d638` (lưu ý: Issue #97 tham chiếu `2138fd2`, là commit cũ hơn trên cùng nhánh PR #80).
- **Tệp tài sản bên thứ ba đã có sẵn:** xem [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md) (42 logo PNG ngân hàng + `banks.json` trong `app/src/main/assets/vietqr/`).

---

## Cảnh báo tuân thủ trước phát hành

1. **Thiếu tệp `LICENSE` tại thư mục gốc repository:**
   - [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md) (dòng 5, 24) tuyên bố mã nguồn được phát hành theo **GNU General Public License v3.0** và trỏ tới `../LICENSE`, tuy nhiên tại `origin/main` (`5d628a9`) **chưa tồn tại tệp `LICENSE`** ở root và GitHub API trả về `license: null`.
   - Hành động cần làm trước khi phát hành / mở mã nguồn: chủ dự án cần xác nhận giấy phép chính thức của NotePay và thêm tệp `LICENSE` tương ứng vào thư mục gốc. Nếu NotePay sử dụng mã chuyển thể từ **Morphe Manager (GPL-3.0)** (xem mục 3 bên dưới), dự án bắt buộc phải tuân thủ GPL-3.0 (kèm đầy đủ văn bản GPL-3.0, giữ thông báo bản quyền, đánh dấu rõ phần sửa đổi theo Điều 7c và không dùng nhãn hiệu `"Morphe"` theo Điều 7e).
2. **`packaging.resources.excludes` loại bỏ tệp `LICENSE`/`NOTICE` khỏi APK:**
   - Tại [`app/build.gradle.kts`](../app/build.gradle.kts) (dòng 154–160), cấu hình hiện đang loại trừ `META-INF/{AL2.0,LGPL2.1}`, `META-INF/LICENSE*` và `META-INF/NOTICE*`.
   - Hệ quả: các thông báo bản quyền/`NOTICE` của thư viện Apache-2.0 / MIT / EPL-1.0 (ví dụ `zxing` `NOTICE`, `junit4` `NOTICE.txt`) **không được đóng gói tự động** trong APK/AAB phát hành. Trước khi phát hành bản public/Play Store, cần có màn hình "Giấy phép mã nguồn mở" trong ứng dụng (hoặc bundle tệp thông báo trong `assets/` / công bố kèm release notes).
3. **42 logo ngân hàng trong `app/src/main/assets/vietqr/logos/`:**
   - Được đồng bộ qua [`scripts/sync-vietqr-banks.ps1`](../scripts/sync-vietqr-banks.ps1) từ endpoint `https://api.vietqr.io/v2/banks`. Không kèm hồ sơ bản quyền/giấy phép phân phối lại. Xem chi tiết và lộ trình xử lý trong [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md).

---

## Phân loại nguồn gốc mã nguồn & mẫu thiết kế

### (a) Ý tưởng / pattern thiết kế (Design ideas / patterns)

Chỉ chia sẻ ý tưởng UI/kiến trúc chung (không có bằng chứng sao chép mã nguồn trực tiếp):

| Thành phần trong NotePay | Vị trí / Trạng thái | Nguồn tham khảo | Giấy phép upstream | Đánh giá |
| --- | --- | --- | --- | --- |
| `SnowCapOverlay` (hiệu ứng tuyết phủ trên 2 vai nút pill) | `origin/main` ([`SeasonalAccent.kt`](../app/src/main/java/com/notepay/core/designsystem/component/button/SeasonalAccent.kt), L27–158; PR #77) | **ForumFlash** (được nhắc trong Issue #97 / báo cáo F15) | **Chưa xác minh** | **Chưa xác minh / chỉ tham khảo ý tưởng UI.** Không tìm thấy mã nguồn Android/Compose công khai khớp với ForumFlash. Tìm kiếm GitHub chỉ trả về `linhtran35253020206/forumflash-web` (web học tiếng Anh Spring Boot + React, `license: null`), không liên quan tới Compose `SnowCapOverlay`. Mã Bézier `buildLeftSnowCap`/`buildRightSnowCap` là hình học vẽ Canvas tự viết trong NotePay. |
| `LiquidButton` (tên API/signature tương đồng ví dụ catalog) | `origin/main` ([`LiquidButton.kt`](../app/src/main/java/com/notepay/core/designsystem/component/button/LiquidButton.kt)) | [`Kyant0/AndroidLiquidGlass`](https://github.com/Kyant0/AndroidLiquidGlass) tag `2.0.0` (`bebb11a91bd97bf1dabde479f3b332ad9898731f`) | `Apache-2.0` ([LICENSE](https://github.com/Kyant0/AndroidLiquidGlass/blob/bebb11a91bd97bf1dabde479f3b332ad9898731f/LICENSE)) | Khác biệt rõ về triển khai: bản catalog upstream dùng `drawBackdrop` + `InteractiveHighlight` + `vibrancy()`/`blur()`/`lens()`, còn `LiquidButton.kt` hiện tại của NotePay là nút đặc (solid `Row` + `background` + `notePayPressScale`). |
| `ThemeTraits` (khái niệm tầng thuộc tính thẩm mỹ tách khỏi `ColorScheme`) | **Pending in PR #80** (`3c7d638`) | [`MorpheApp/morphe-manager`](https://github.com/MorpheApp/morphe-manager) | `GPL-3.0` | **Lưu ý:** Ý tưởng là pattern chung, nhưng *cách hiện thực hóa* trong PR #80 sát cấu trúc upstream — xem phân loại **(c)** bên dưới. |

### (b) Mã tự viết trong NotePay (Original NotePay code)

Không tìm thấy tham chiếu hay đối chiếu mã nguồn bên thứ ba tương ứng:

| Tệp / Module | Trạng thái | Ghi chú |
| --- | --- | --- |
| `AppSurfaceCard.kt` | `origin/main` (PR #77) | Tổng hợp `iosCardShadow`, `Surface`, `notePayPressScale` theo token NotePay v5. |
| `PrimaryActionButton.kt` | `origin/main` (PR #77) | Nút pill CTA `ink`/`onInk`, hỗ trợ scale font tiếng Việt và khe cắm `SeasonalAccent`. |
| `AmbientMotionState.kt` | `origin/main` (PR #77) | Helper kết hợp `rememberNotePayReducedMotion()` và `Lifecycle.State.STARTED`. |
| `StreakFlameArt.kt`, `StreakStatusSheet.kt`, `AnimatedStreakBadge.kt` | `origin/main` (PR #77) | Tách từ file `AnimatedStreakBadge.kt` gốc của NotePay. |
| `SeasonalEvent.kt`, `BlossomCornerOverlay`, `LanternCornerOverlay` (trong `SeasonalAccent.kt`) | **Pending in PR #80** (`3c7d638`) | Lịch Tết Nguyên Đán / Trung Thu Việt Nam (2026–2030, GMT+7) và hình vẽ hoa mai/đèn lồng Canvas tự viết. |
| `WidgetCoroutineScopes.kt` | **Pending in PR #80** (`3c7d638`) | Scope `SupervisorJob + Dispatchers.IO` kèm `withTimeout` cho widget NotePay. |
| `VietQrGenerator.kt` | `origin/main` | Tạo payload EMV cục bộ; xem thêm lưu ý nhãn hiệu trong [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md). |
| `PureKotlinXlsxExporter.kt` | `origin/main` | Tự viết bằng Kotlin thuần để tránh kéo dependency nặng như Apache POI (chỉ nhắc tên trong comment). |

### (c) Mã chuyển thể / cấu trúc sát upstream (Adapted / closely derived code)

> **Quan trọng:** Cả 4 tệp dưới đây **chưa có trên `origin/main` (`5d628a9`)** — chúng đang nằm trong **PR #80** (`refactor/design-system-wave3` @ `3c7d638`, **pending in PR #80**).

Đối chiếu trực tiếp với upstream **`MorpheApp/morphe-manager`**:
- **URL repository:** https://github.com/MorpheApp/morphe-manager
- **Revision đã kiểm tra (HEAD `main` / v2.13.0):** `f0426d58b56198504f46bda59714235fb1237d7d` (`2026-12-27`)
- **Giấy phép tại revision:** **GNU General Public License v3.0 (`GPL-3.0`)** — [LICENSE](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/LICENSE)
- **Tệp `NOTICE` upstream:** [NOTICE](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/NOTICE), gồm:
  - Tuyên bố miễn trừ bảo hành (`Portions of this software are provided "AS IS" by the Morphe software project...`).
  - **GPLv3 Section 7c (Prohibiting Misrepresentation of Origin):** cấm xuyên tạc nguồn gốc; phiên bản đã sửa đổi phải được nhận diện và đánh dấu rõ là khác bản gốc.
  - **GPLv3 Section 7e (Declining Grant of Trademark Rights):** không cấp quyền sử dụng tên `"Morphe"` hoặc nhãn hiệu/logo của Morphe.

| Tệp trong PR #80 (`3c7d638`) | Tệp đối chiếu trong `MorpheApp/morphe-manager` (`f0426d58...`) | Mức độ tương đồng & khác biệt đã xác minh | Hành động khuyến nghị trước khi merge PR #80 / phát hành |
| --- | --- | --- | --- |
| `ThemeTraits.kt` (L12–66) | [`ui/theme/ThemeTraits.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/theme/ThemeTraits.kt) (file commit gần nhất: `755fc9c446c335d9489db8abc1e5ca32413464c0`) | **Chuyển thể / rút gọn từ upstream:** trùng tên class/fields (`monochrome`, `colorAccents`, `outlines`, `blur`), `LocalThemeTraits`, `ThemeTraitsDefaults` và tên hàm (`outlines`, `blur`, `outline`, `accentColor`, `surfaceColor`). PR #80 có ghi chú *"inspired by morphe-manager's ThemeTraits pattern"*, nhưng lược bỏ các hàm `borderColor`, `cardElevation`, `dividerColor`, `textShadow`, `iconBackground`, `iconTint`, `contentColor`, `accentColorOrNull`. | Giữ thông báo bản quyền `Copyright 2026 Morphe` + ghi chú đã sửa đổi (GPLv3 §5a & §7c) + đảm bảo repo gốc có `LICENSE` GPL-3.0, **hoặc** thiết kế/viết lại độc lập nếu dự án không muốn chịu nghĩa vụ GPL-3.0. |
| `CardBorder.kt` (L1–74) | [`ui/screen/shared/CardBorder.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/CardBorder.kt) (file commit gần nhất: `5ca75dfaa01287b6597d04d3db738da437e1716d`) | **Chuyển thể sát upstream (thiếu header bản quyền gốc):** trùng tên `CardBorder`, `Width`, `TINTED_ALPHA` (`0.28f` vs `0.25f`), `of()`, `state()`, `neutral`, `tinted()`, và logic `Modifier.sheetBorder()` (`drawWithCache` → `Path.addOutline` → `translate(inset)` → `clipRect(bottom = size.height - strokeWidth)` → `drawPath`). PR #80 chưa giữ header `Copyright 2026 Morphe` và chưa ghi nguồn trong file. | Bắt buộc bổ sung attribution `Copyright 2026 Morphe` + ghi rõ phần đã chỉnh sửa (GPLv3 §5a, §7c) trước khi merge PR #80, **hoặc** thay bằng triển khai tự viết. |
| `ConnectedShapes.kt` (L1–65) | [`ui/screen/shared/ConnectedShapes.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/ConnectedShapes.kt) (file commit gần nhất: `3f47ca0c7f1c3ebf34373f0cbc5383b2c6a1dd91`) | **Chuyển thể / rút gọn sát upstream (thiếu header bản quyền gốc):** trùng tên class `ConnectedShapes private constructor(outer: CornerSize)`, `CornerSize(4.dp)`, 6 thuộc tính (`single`, `leading`, `middle`, `trailing`, `top`, `bottom`), đổi tên hàm `inColumn`/`inRow` → `verticalItemShape`/`horizontalItemShape`, đổi companion `Pill`/`Card` → `of(outer: Dp = 20.dp)`, lược bỏ `animateCornersAsState`/`AnimatedCorners`/`LerpCornerSize`. | Bổ sung attribution `Copyright 2026 Morphe` + ghi rõ phần chỉnh sửa (GPLv3 §5a, §7c) trước khi merge PR #80, **hoặc** thay bằng triển khai tự viết. |
| `CardBackground.kt` (L1–61) | [`ui/screen/shared/CardBackground.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/CardBackground.kt) (`f73a8c9158a6a30438216e30c91ca916e3fc9523`) & [`ui/theme/ColorUtils.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/theme/ColorUtils.kt) | **Chuyển thể một phần:** trùng `LocalCardBackground`, `distinctFromCard()`, ngưỡng tách luminance `0.15f` (`DEFAULT_MIN_SEPARATION` vs `CardSeparation`). Phần `Color.ensureMinSeparation()` trong PR #80 dùng binary search trên `lerp(this, target, mid)` (tự viết lại, khác với `darken`/`lighten` tuyến tính trong `ensureContrast()` của upstream). Chưa có header bản quyền gốc trong file. | Ghi rõ `LocalCardBackground` / `distinctFromCard` chuyển thể từ Morphe (GPLv3 §5a, §7c) hoặc viết lại/đổi cấu trúc nếu không dùng GPL-3.0. |

> **Trách nhiệm thương hiệu (GPLv3 §7e):** NotePay không được phép sử dụng tên `"Morphe"` hoặc logo/nhãn hiệu Morphe trong giao diện người dùng, tên sản phẩm, tài liệu quảng bá hay nội dung ngụ ý được Morphe chứng thực.

---

### (d) Thư viện bên thứ ba & nghĩa vụ attribution/NOTICE

Rà soát toàn bộ [`gradle/libs.versions.toml`](../gradle/libs.versions.toml) và [`app/build.gradle.kts`](../app/build.gradle.kts) tại `origin/main` (`5d628a9`), cùng dependency mới chờ merge trong PR #80 (`3c7d638`).

#### 1. Dependency mới / nổi bật gần đây

| Artifact (`group:name:version`) | Trạng thái nhánh | Nguồn upstream | Revision đã kiểm tra (commit SHA) | Giấy phép | Tệp LICENSE/NOTICE upstream | Nghĩa vụ chính |
| --- | --- | --- | --- | --- | --- | --- |
| `org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2` | **Pending in PR #80** (`3c7d638`) | [`Kotlin/kotlinx.collections.immutable`](https://github.com/Kotlin/kotlinx.collections.immutable) | tag `v0.5.2` → `9f961e4dd419dff58ffea164dd41ebba68acc8d6` | `Apache-2.0` | `LICENSE.txt` (không có `NOTICE`) | Giữ bản sao Apache-2.0 và thông báo bản quyền khi phân phối. |
| `io.github.kyant0:backdrop-android:2.0.0` | `origin/main` | [`Kyant0/AndroidLiquidGlass`](https://github.com/Kyant0/AndroidLiquidGlass) | tag `2.0.0` → `bebb11a91bd97bf1dabde479f3b332ad9898731f` | `Apache-2.0` | `LICENSE` (không có `NOTICE`) | Giữ bản sao Apache-2.0. Đã xác minh tọa độ publish `io.github.kyant0:backdrop:2.0.0` (variant Android `-android`) trong `backdrop/build.gradle.kts` dòng 88. |
| `com.google.android.gms:play-services-mlkit-text-recognition:19.0.2` | `origin/main` (`5f50fe8`) | Google Play Services / ML Kit ([ML Kit Terms](https://developers.google.com/ml-kit/terms)) | **Chưa xác minh** (binary AAR không có repo OSS) | Điều khoản độc quyền Google ML Kit / Android SDK (**không phải OSS**) | **Chưa xác minh** (nằm trong AAR Maven) | Tuân thủ [ML Kit Terms](https://developers.google.com/ml-kit/terms) và [Android SDK Terms](https://developer.android.com/studio/terms); không tái phân phối riêng lẻ tệp AAR. |
| `com.google.mlkit:genai-prompt:1.0.0-beta4` | `origin/main` | Google ML Kit / Android AICore ([ML Kit Terms](https://developers.google.com/ml-kit/terms)) | **Chưa xác minh** (binary AAR không có repo OSS) | Điều khoản độc quyền Google ML Kit / Android SDK (**không phải OSS**) | **Chưa xác minh** (nằm trong AAR Maven) | Tuân thủ [ML Kit Terms](https://developers.google.com/ml-kit/terms) và [Android SDK Terms](https://developer.android.com/studio/terms). |

#### 2. Thư viện runtime & SDK đang sử dụng trên `origin/main`

| Nhóm / Artifact (`gradle/libs.versions.toml`) | Nguồn upstream | Revision đã kiểm tra (commit SHA) | Giấy phép | Tệp NOTICE / Attribution |
| --- | --- | --- | --- | --- |
| **AndroidX** (`core-ktx:1.19.0`, `lifecycle-*:2.11.0`, `activity-compose:1.13.0`, `compose-bom:2026.09.00`, `material3:1.4.0`, `material-icons-extended:1.7.8`, `material3-adaptive:1.3.0`, `window-core:1.5.1`, `navigation-compose:2.10.2`, `room-*:2.8.5`, `datastore-preferences:1.3.0`, `core-splashscreen:1.2.0`, `work-runtime-ktx:2.12.0`, `hilt-*:1.4.0`, `credentials:1.3.0`) | [`androidx/androidx`](https://github.com/androidx/androidx) | Nhánh `androidx-main` (commit riêng cho từng artifact: **Chưa xác minh**) | `Apache-2.0` | `LICENSE.txt`; giữ thông báo Apache-2.0 trong bản phân phối. |
| **Google Dagger / Hilt** (`hilt-android:2.60.1`, `hilt-android-compiler:2.60.1`) | [`google/dagger`](https://github.com/google/dagger) | tag `dagger-2.60.1` → `f7a89b6cea7d47167f2d5f9912f61f3fee333d88` | `Apache-2.0` | `LICENSE.txt` (không có `NOTICE`). |
| **Firebase Android SDK** (`firebase-bom:33.10.0`, `firebase-auth`) | [`firebase/firebase-android-sdk`](https://github.com/firebase/firebase-android-sdk) | Nhánh `main` (commit riêng của BoM `33.10.0`: **Chưa xác minh**) | `Apache-2.0` | Mã SDK mã nguồn mở Apache-2.0; lưu ý các thành phần Play Services đi kèm (`play-services-*`, `googleid:1.1.1`) chịu [Android SDK Terms](https://developer.android.com/studio/terms) (**Chưa xác minh** license file trong AAR). |
| **Kotlin & Kotlinx** (`kotlin:2.2.10`, `kotlinx-coroutines-*:1.11.0`, `kotlinx-datetime:0.8.0`, `kotlinx-serialization-json:1.9.0`) | [`JetBrains/kotlin`](https://github.com/JetBrains/kotlin), [`Kotlin/kotlinx.coroutines`](https://github.com/Kotlin/kotlinx.coroutines), [`Kotlin/kotlinx-datetime`](https://github.com/Kotlin/kotlinx-datetime), [`Kotlin/kotlinx.serialization`](https://github.com/Kotlin/kotlinx.serialization) | `coroutines@1.11.0` → `8564f65764d3d05893cec026c6e94250e2b23874`; `datetime@v0.8.0` → `591ce9bd83df08322105e10d51f90b2baa5355cd`; `serialization@v1.9.0` → `16306f4c97e21e4d134bf1bb95fc20a61927f6b0`; `kotlin@2.2.10` (**Chưa xác minh** SHA) | `Apache-2.0` | `LICENSE.txt` (`JetBrains/kotlin` có thêm `NOTICE.txt` và `license/third_party`). |
| **Supabase Kotlin** (`supabase-kt` BoM `3.2.2`: `auth-kt`, `postgrest-kt`, `realtime-kt`) | [`supabase/supabase-kt`](https://github.com/supabase/supabase-kt) | tag `3.2.2` → `7573d6fac215c1126a8ca57319eaef75f4f582eb` | `MIT` | `LICENSE` (giữ thông báo bản quyền MIT và permission notice). |
| **Ktor Client OkHttp** (`ktor-client-okhttp:3.6.2`) | [`ktorio/ktor`](https://github.com/ktorio/ktor) | tag `3.6.2` → `60750836b699bb3f138c8c5dca3828e780b17eeb` | `Apache-2.0` | `LICENSE` (không có `NOTICE`). |
| **Coil 3** (`coil-compose:3.2.0`, `coil-network-okhttp:3.2.0`) | [`coil-kt/coil`](https://github.com/coil-kt/coil) | tag `3.2.0` → `ddc32e4ff729c6967edca290a4178f7d1aad74aa` | `Apache-2.0` | `LICENSE.txt` (không có `NOTICE`). |
| **ZXing Core** (`com.google.zxing:core:3.5.4`) | [`zxing/zxing`](https://github.com/zxing/zxing) | tag `zxing-3.5.4` → `f651b0a0375676e47144f73397dddff8868b0e4c` | `Apache-2.0` | **`NOTICE` bắt buộc lưu giữ** (trích dẫn bên dưới). |
| **KSP / AGP / Google Services Plugin** (`ksp:2.3.2`, `agp:9.3.3`, `google-services:4.4.2`) | [`google/ksp`](https://github.com/google/ksp) (build-time only); AGP & Google Services: **Chưa xác minh** repo/commit | `ksp@2.3.2` → `2c885aff55ff34957e22c76c674a3aaf5d12b6fc`; AGP/google-services (**Chưa xác minh**) | `Apache-2.0` (KSP); AGP/google-services theo [Android SDK Terms](https://developer.android.com/studio/terms) | Chỉ dùng lúc build, không đóng gói runtime. |

#### 3. Thư viện kiểm thử & phân tích tĩnh (build/test-only, không đóng gói vào APK release)

| Artifact (`gradle/libs.versions.toml`) | Nguồn upstream | Revision đã kiểm tra (commit SHA) | Giấy phép | Tệp LICENSE/NOTICE |
| --- | --- | --- | --- | --- |
| `dev.detekt:2.0.0-alpha.6` | [`detekt/detekt`](https://github.com/detekt/detekt) | tag `v2.0.0-alpha.6` → `401c64bf232db0dcb054a7cfd0ca5fed3a095bc6` | `Apache-2.0` | `LICENSE` |
| `io.nlopez.compose.rules:detekt:0.6.7` | [`mrmans0n/compose-rules`](https://github.com/mrmans0n/compose-rules) | tag `v0.6.7` → `fa96d5d0d3f4c1d387a0c8b4f45c6a397a3e47c4` | `Apache-2.0` | `LICENSE.md` |
| `junit:junit:4.13.2` | [`junit-team/junit4`](https://github.com/junit-team/junit4) | tag `r4.13.2` → `05fe2a64f59127c02135be22f416e91260d6ede6` | `EPL-1.0` | `LICENSE-junit.txt`, `NOTICE.txt` (xem trích dẫn bên dưới). |
| `io.mockk:mockk:1.14.12` | [`mockk/mockk`](https://github.com/mockk/mockk) | tag `1.14.12` → `2d845094a32c11d3ebdadfa2d7fa5da2c4bd4547` | `Apache-2.0` | `LICENSE` |
| `app.cash.turbine:turbine:1.2.1` | [`cashapp/turbine`](https://github.com/cashapp/turbine) | tag `1.2.1` → `8e53fc14c72c55f7450e44ef7641ba57410dcc6a` | `Apache-2.0` | `LICENSE.txt` |
| `com.google.truth:truth:1.4.5` | [`google/truth`](https://github.com/google/truth) | tag `v1.4.5` → `0c43ea072f7e8d9a6644db3229cfd3bbc359aaaf` | `Apache-2.0` | `LICENSE` |
| `org.robolectric:robolectric:4.18` | [`robolectric/robolectric`](https://github.com/robolectric/robolectric) | tag `robolectric-4.18` → `276b95bb8d65f5258781eb9e746a5c754b515c17` | `MIT` (đã xác minh trực tiếp nội dung `LICENSE`) | `LICENSE` |
| `androidx.test.ext:junit:1.3.0`, `androidx.test.espresso:espresso-core:3.7.0` | [`androidx/androidx`](https://github.com/androidx/androidx) | **Chưa xác minh** commit SHA riêng | `Apache-2.0` | `LICENSE.txt` |

> **Lưu ý về dependency gián tiếp (transitive):** Các thư viện runtime như OkHttp (kéo bởi `coil-network-okhttp` và `ktor-client-okhttp`) và Java Hamcrest (kéo bởi `junit4`) chưa được liệt kê từng artifact riêng lẻ vì Gradle local trên môi trường audit gặp `HTTP 429` khi tải từ Maven Central. Cần chạy báo cáo license plugin (ví dụ `aboutlibraries` hoặc `gradle-license-report`) trong CI trước bản phát hành chính thức.

---

## Trích dẫn `NOTICE` đã xác minh

### ZXing (`zxing/zxing@zxing-3.5.4`, Apache-2.0)

Nguồn: https://github.com/zxing/zxing/blob/f651b0a0375676e47144f73397dddff8868b0e4c/NOTICE

```text
--------------------------------------------------------------------------------
NOTICES FOR BARCODE4J
--------------------------------------------------------------------------------

Barcode4J
Copyright 2002-2010 Jeremias Märki
Copyright 2005-2006 Dietmar Bürkle

Portions of this software were contributed under section 5 of the
Apache License. Contributors are listed under:
http://barcode4j.sourceforge.net/contributors.html

--------------------------------------------------------------------------------
NOTICES FOR JCOMMANDER
--------------------------------------------------------------------------------

Copyright 2010 Cedric Beust cedric@beust.com
```

### JUnit 4 (`junit-team/junit4@r4.13.2`, EPL-1.0 — test-only)

Nguồn: https://github.com/junit-team/junit4/blob/05fe2a64f59127c02135be22f416e91260d6ede6/NOTICE.txt

```text
   ===================================================================================
   ==  Notices and attributions required by libraries that the project depends on   ==
   ===================================================================================

 The JUnit depends on Java Hamcrest (http://hamcrest.org/JavaHamcrest/).
```

### Morphe Manager (`MorpheApp/morphe-manager@f0426d58...`, GPL-3.0 — áp dụng nếu giữ mã chuyển thể trong PR #80)

Nguồn: https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/NOTICE

```text
Morphe NOTICE

https://github.com/MorpheApp/morphe-manager

=============

Portions of this software are provided "AS IS" by the Morphe software project.
Any express or implied warranties, including the implied warranties of
merchantability and fitness for a particular purpose, are disclaimed.


GPLv3 Section 7c: Prohibiting Misrepresentation of Origin

You are prohibited from misrepresenting the origin of the Program,
and modified versions of the Program must be identified and marked in
reasonable ways as different from the original version so as not to cause
confusion regarding their origin.


GPLv3 Section 7e: Declining Grant of Trademark Rights

This License does not grant any rights or permission under trademark law
to use the name "Morphe" or any of the Program's trade names, trademarks,
service marks, or logos.
```

---

## Danh sách kiểm tra trước phát hành (Action items)

- [ ] Xác nhận giấy phép chính thức của repository NotePay và thêm tệp `LICENSE` vào thư mục gốc (hiện bị thiếu dù [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md) đang tham chiếu `../LICENSE`).
- [ ] Trước khi merge **PR #80**, xử lý 4 tệp sát upstream `MorpheApp/morphe-manager` (`ThemeTraits.kt`, `CardBorder.kt`, `ConnectedShapes.kt`, `CardBackground.kt`): bổ sung header `Copyright 2026 Morphe` + ghi chú đã sửa đổi (GPLv3 §5a, §7c) và bảo đảm dự án tuân thủ GPL-3.0, **hoặc** viết lại độc lập.
- [ ] Xem xét cung cấp màn hình "Giấy phép mã nguồn mở" hoặc đóng gói `THIRD_PARTY_NOTICES.md` vào release do `app/build.gradle.kts` loại bỏ `META-INF/LICENSE*` và `META-INF/NOTICE*`.
- [ ] Hoàn tất kiểm tra dependency gián tiếp (transitive dependencies) bằng công cụ Gradle license report trên CI có truy cập Maven Central đầy đủ.
- [ ] Xử lý quyền sử dụng 42 logo ngân hàng PNG trong `app/src/main/assets/vietqr/logos/` theo [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md).
- [ ] Xác minh lại nguồn gốc ý tưởng ForumFlash nếu nhóm có liên kết/tài liệu nội bộ (hiện trạng: **`Chưa xác minh`**).

---

## Bằng chứng kiểm tra chưa chạy

- Không chạy Gradle build / Detekt / Unit Test cục bộ vì đây là thay đổi tài liệu thuần túy (`docs/THIRD_PARTY_NOTICES.md`) và không chỉnh sửa mã Kotlin/Gradle/XML; đồng thời Maven Central trên môi trường audit trả `HTTP 429` nên chưa sinh báo cáo transitive dependency graph tự động.
- Workflow `.github/workflows/android.yml` có cấu hình `paths-ignore` cho `docs/**` và `**.md`, nên các job Android CI sẽ được bỏ qua tự động cho PR chỉ chứa tài liệu.
