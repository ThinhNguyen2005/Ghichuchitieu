# Thông báo bên thứ ba, nguồn gốc tham khảo và rà soát giấy phép

Tài liệu này ghi nhận kết quả rà soát nguồn gốc mã nguồn, mẫu thiết kế (design pattern), dependency và nghĩa vụ `LICENSE`/`NOTICE` cho **NotePay** (`ThinhNguyen2005/Ghichuchitieu`), phục vụ Issue [#97](https://github.com/ThinhNguyen2005/Ghichuchitieu/issues/97) (phát hiện F15).

> **Phạm vi:** Đây là bản kiểm kê kỹ thuật theo các snapshot được nêu, không cấp giấy phép, không kết luận vi phạm và không chứng nhận đủ điều kiện phát hành. Đối chiếu upstream ban đầu ngày 2026-12-30, cập nhật tình trạng #80 và font ngày 2026-12-31. Các mục chưa ghép được với đúng bản phát hành hoặc chưa kiểm tra đủ được ghi riêng; chưa kiểm kê toàn bộ dependency gián tiếp và chưa xác minh nội dung APK/AAB đã ký.

---

## Phạm vi đối chiếu

- **Nhánh nền đã kiểm tra:** `origin/main` tại commit `5d628a9` (`ci(android): execute Full/Play instrumentation tests on API 34 emulator (#88) (#104)`).
- **PR #77 (đã merge vào `main` tại `9da225d`):** Wave-1 design system primitives (`AppSurfaceCard.kt`, `PrimaryActionButton.kt`, `SeasonalAccent.kt`, `AmbientMotionState.kt`, tách `AnimatedStreakBadge.kt`).
- **PR #79 (đã merge vào `main` tại `5581931` / `15d7cdd`):** Wave-2 thay thế màu hex / `RoundedCornerShape` tĩnh và chuyển các card Tier-1 sang `AppSurfaceCard`.
- **[PR #80](https://github.com/ThinhNguyen2005/Ghichuchitieu/pull/80):** mục (c) lưu đối chiếu lịch sử ở `3c7d638`; commit [`65e6553`](https://github.com/ThinhNguyen2005/Ghichuchitieu/commit/65e655329dab428f343209f2c5f5ff3d42ac75ea) bỏ bốn primitive đang được rà soát và các tham chiếu/test riêng. Không đổi giấy phép và không xác nhận sẵn sàng gộp hoặc phát hành. Issue #97 dẫn snapshot cũ hơn `2138fd2`.
- **Tệp tài sản bên thứ ba đã có sẵn:** xem [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md) (42 logo PNG ngân hàng + `banks.json` trong `app/src/main/assets/vietqr/`).

---

## Cảnh báo tuân thủ trước phát hành

1. **Thiếu tệp `LICENSE` tại thư mục gốc repository:**
   - Tại `origin/main` (`5d628a9`) không có tệp `LICENSE` ở root. Bản cũ của [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md) từng ghi GPL-3.0 và liên kết tới `../LICENSE` không tồn tại; chỉnh mô tả đó không phải là chọn hay đổi giấy phép.
   - Chủ dự án cần xác nhận giấy phép cho nội dung của NotePay. Quyền và thông báo của từng nguồn bên thứ ba phải được đánh giá riêng nếu còn phân phối nguồn đó hoặc đưa trở lại trong tương lai.
2. **`packaging.resources.excludes` loại bỏ tệp `LICENSE`/`NOTICE` khỏi APK:**
   - Tại [`app/build.gradle.kts`](../app/build.gradle.kts) (dòng 154–160), cấu hình hiện đang loại trừ `META-INF/{AL2.0,LGPL2.1}`, `META-INF/LICENSE*` và `META-INF/NOTICE*`.
   - Các mục khớp mẫu này không đi vào gói theo đường đóng gói `META-INF`; chưa xác minh các đường thông báo khác trong artifact. Tách thư viện runtime (ví dụ ZXing) khỏi thư viện chỉ dùng kiểm thử (ví dụ JUnit). Xác định và kiểm chứng cách phân phối thông báo theo từng thư viện thực sự đi vào APK/AAB.
3. **42 logo ngân hàng trong `app/src/main/assets/vietqr/logos/`:**
   - Được đồng bộ qua [`scripts/sync-vietqr-banks.ps1`](../scripts/sync-vietqr-banks.ps1) từ endpoint `https://api.vietqr.io/v2/banks`. Không tìm thấy hồ sơ quyền phân phối lại trong snapshot kiểm tra. Xem chi tiết trong [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md).
4. **Hai font TTF được đóng gói trong `app/src/main/res/font/`:**
   - [`inter_variable.ttf`](../app/src/main/res/font/inter_variable.ttf), Git blob `4ab79e0102bbe0ffa1ed879b13e52ac8c6487833`: name table ghi Inter Variable 4.001, `git-9221beed3` và SIL OFL 1.1. Tham chiếu [Inter OFL upstream](https://github.com/rsms/inter/blob/master/LICENSE.txt).
   - [`fraunces_variable.ttf`](../app/src/main/res/font/fraunces_variable.ttf), Git blob `acd422aa4a6c4dc97bf66217e85d61c498e4c386`: name table ghi Fraunces SemiBold 1.000, `b76b70a41` và URL OFL. Tham chiếu [Fraunces OFL upstream](https://github.com/undercasetype/Fraunces/blob/master/OFL.txt).
   - Cập nhật: Inter trùng từng byte với `InterVariable.ttf` trong [Inter v4.1 chính thức](https://github.com/rsms/inter/releases/tag/v4.1); [bản OFL nguyên văn từ archive](licenses/Inter-v4.1-OFL.txt) được lưu làm bằng chứng nguồn, chưa đóng gói app. Fraunces thực tế là font tĩnh SemiBold (weight 600, không có `fvar`), chưa tìm được tệp upstream trùng từng byte. Xem [đối chiếu bổ sung và hash](PROVENANCE_FOLLOWUP_97.md). Vẫn kiểm tra giấy phép/thông báo trong artifact thật.

---

## Phân loại nguồn gốc mã nguồn & mẫu thiết kế

### (a) Ý tưởng / pattern thiết kế (Design ideas / patterns)

Mẫu tham khảo hoặc nguồn được nhắc. Không tìm thấy nguồn không đồng nghĩa đã chứng minh triển khai độc lập:

| Thành phần trong NotePay | Vị trí / Trạng thái | Nguồn tham khảo | Giấy phép upstream | Đánh giá |
| --- | --- | --- | --- | --- |
| `SnowCapOverlay` (hiệu ứng tuyết phủ trên 2 vai nút pill) | `origin/main` ([`SeasonalAccent.kt`](../app/src/main/java/com/notepay/core/designsystem/component/button/SeasonalAccent.kt), L27–158; PR #77) | **ForumFlash** (được nhắc trong Issue #97 / báo cáo F15) | **Chưa xác minh** | **Chưa xác minh nguồn.** Không tìm thấy mã nguồn Android/Compose công khai khớp với ForumFlash. Tìm kiếm GitHub chỉ trả về `linhtran35253020206/forumflash-web` (web học tiếng Anh Spring Boot + React, `license: null`), không liên quan tới Compose `SnowCapOverlay`. Có triển khai Bézier `buildLeftSnowCap`/`buildRightSnowCap` trong NotePay; chưa đủ tài liệu để xác nhận nguồn hoặc lịch sử tạo mã. |
| `LiquidButton` (tên API/signature tương đồng ví dụ catalog) | `origin/main` ([`LiquidButton.kt`](../app/src/main/java/com/notepay/core/designsystem/component/button/LiquidButton.kt)) | [`Kyant0/AndroidLiquidGlass`](https://github.com/Kyant0/AndroidLiquidGlass) tag `2.0.0` (`bebb11a91bd97bf1dabde479f3b332ad9898731f`) | `Apache-2.0` ([LICENSE](https://github.com/Kyant0/AndroidLiquidGlass/blob/bebb11a91bd97bf1dabde479f3b332ad9898731f/LICENSE)) | Khác biệt rõ về triển khai: bản catalog upstream dùng `drawBackdrop` + `InteractiveHighlight` + `vibrancy()`/`blur()`/`lens()`, còn `LiquidButton.kt` hiện tại của NotePay là nút đặc (solid `Row` + `background` + `notePayPressScale`). |
| `ThemeTraits` (khái niệm tầng thuộc tính thẩm mỹ tách khỏi `ColorScheme`) | Snapshot lịch sử `3c7d638` (đã bỏ ở `65e6553`) | [`MorpheApp/morphe-manager`](https://github.com/MorpheApp/morphe-manager) | `GPL-3.0` | **Lưu ý:** Ý tưởng là pattern chung, nhưng *cách hiện thực hóa* trong PR #80 sát cấu trúc upstream — xem phân loại **(c)** bên dưới. |

### (b) Triển khai trong NotePay chưa tìm thấy nguồn tương ứng

Trong phạm vi kiểm tra hiện tại không tìm thấy nguồn mã tương ứng; đây không phải chứng nhận tính nguyên gốc.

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

> **Đối chiếu lịch sử:** Bốn tệp dưới đây xuất hiện trong `3c7d638`, không có trên main `5d628a9` và đã được bỏ khỏi candidate [`65e6553`](https://github.com/ThinhNguyen2005/Ghichuchitieu/commit/65e655329dab428f343209f2c5f5ff3d42ac75ea). Giữ ghi nhận để không mất dấu nguồn. Loại bỏ khỏi candidate không phải là đánh giá toàn bộ lịch sử phân phối.

Đối chiếu trực tiếp với upstream **`MorpheApp/morphe-manager`**:
- **URL repository:** https://github.com/MorpheApp/morphe-manager
- **Revision đã kiểm tra (HEAD `main` / v2.13.0):** `f0426d58b56198504f46bda59714235fb1237d7d` (`2026-12-27`)
- **Giấy phép tại revision:** **GNU General Public License v3.0 (`GPL-3.0`)** — [LICENSE](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/LICENSE)
- **Tệp `NOTICE` upstream:** [NOTICE](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/NOTICE), gồm:
  - Tuyên bố miễn trừ bảo hành (`Portions of this software are provided "AS IS" by the Morphe software project...`).
  - **GPLv3 Section 7c (Prohibiting Misrepresentation of Origin):** cấm xuyên tạc nguồn gốc; phiên bản đã sửa đổi phải được nhận diện và đánh dấu rõ là khác bản gốc.
  - **GPLv3 Section 7e (Declining Grant of Trademark Rights):** không cấp quyền sử dụng tên `"Morphe"` hoặc nhãn hiệu/logo của Morphe.

| Tệp trong PR #80 (`3c7d638`) | Tệp đối chiếu trong `MorpheApp/morphe-manager` (`f0426d58...`) | Mức độ tương đồng & khác biệt đã xác minh | Tình trạng |
| --- | --- | --- | --- |
| `ThemeTraits.kt` (L12–66) | [`ui/theme/ThemeTraits.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/theme/ThemeTraits.kt) (file commit gần nhất: `755fc9c446c335d9489db8abc1e5ca32413464c0`) | **Chuyển thể / rút gọn từ upstream:** trùng tên class/fields (`monochrome`, `colorAccents`, `outlines`, `blur`), `LocalThemeTraits`, `ThemeTraitsDefaults` và tên hàm (`outlines`, `blur`, `outline`, `accentColor`, `surfaceColor`). PR #80 có ghi chú *"inspired by morphe-manager's ThemeTraits pattern"*, nhưng lược bỏ các hàm `borderColor`, `cardElevation`, `dividerColor`, `textShadow`, `iconBackground`, `iconTint`, `contentColor`, `accentColorOrNull`. | Đã bỏ khỏi `65e6553`; nếu đưa lại, xem lại nguồn, quyền và thông báo trước khi phân phối. |
| `CardBorder.kt` (L1–74) | [`ui/screen/shared/CardBorder.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/CardBorder.kt) (file commit gần nhất: `5ca75dfaa01287b6597d04d3db738da437e1716d`) | **Chuyển thể sát upstream (thiếu header bản quyền gốc):** trùng tên `CardBorder`, `Width`, `TINTED_ALPHA` (`0.28f` vs `0.25f`), `of()`, `state()`, `neutral`, `tinted()`, và logic `Modifier.sheetBorder()` (`drawWithCache` → `Path.addOutline` → `translate(inset)` → `clipRect(bottom = size.height - strokeWidth)` → `drawPath`). PR #80 chưa giữ header `Copyright 2026 Morphe` và chưa ghi nguồn trong file. | Đã bỏ khỏi `65e6553`; nếu đưa lại, xem lại nguồn, quyền và thông báo trước khi phân phối. |
| `ConnectedShapes.kt` (L1–65) | [`ui/screen/shared/ConnectedShapes.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/ConnectedShapes.kt) (file commit gần nhất: `3f47ca0c7f1c3ebf34373f0cbc5383b2c6a1dd91`) | **Chuyển thể / rút gọn sát upstream (thiếu header bản quyền gốc):** trùng tên class `ConnectedShapes private constructor(outer: CornerSize)`, `CornerSize(4.dp)`, 6 thuộc tính (`single`, `leading`, `middle`, `trailing`, `top`, `bottom`), đổi tên hàm `inColumn`/`inRow` → `verticalItemShape`/`horizontalItemShape`, đổi companion `Pill`/`Card` → `of(outer: Dp = 20.dp)`, lược bỏ `animateCornersAsState`/`AnimatedCorners`/`LerpCornerSize`. | Đã bỏ khỏi `65e6553`; nếu đưa lại, xem lại nguồn, quyền và thông báo trước khi phân phối. |
| `CardBackground.kt` (L1–61) | [`ui/screen/shared/CardBackground.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/screen/shared/CardBackground.kt) (`f73a8c9158a6a30438216e30c91ca916e3fc9523`) & [`ui/theme/ColorUtils.kt`](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/app/src/main/java/app/morphe/manager/ui/theme/ColorUtils.kt) | **Chuyển thể một phần:** trùng `LocalCardBackground`, `distinctFromCard()`, ngưỡng tách luminance `0.15f` (`DEFAULT_MIN_SEPARATION` vs `CardSeparation`). Phần `Color.ensureMinSeparation()` trong PR #80 dùng binary search trên `lerp(this, target, mid)` (tự viết lại, khác với `darken`/`lighten` tuyến tính trong `ensureContrast()` của upstream). Chưa có header bản quyền gốc trong file. | Đã bỏ khỏi `65e6553`; nếu đưa lại, xem lại nguồn, quyền và thông báo trước khi phân phối. |

> **Nhãn hiệu:** NOTICE của upstream ghi rõ giấy phép không cấp quyền nhãn hiệu. Việc ghi nguồn trong tài liệu này không phải là sử dụng nhãn hiệu để quảng bá hay tuyên bố được Morphe chứng thực.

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

## NOTICE tham chiếu theo snapshot

- [ZXing NOTICE](https://github.com/zxing/zxing/blob/f651b0a0375676e47144f73397dddff8868b0e4c/NOTICE): có ghi nhận Barcode4J và JCommander. Xác định nội dung cần giữ đối với artifact runtime đang dùng.
- [JUnit 4 NOTICE](https://github.com/junit-team/junit4/blob/05fe2a64f59127c02135be22f416e91260d6ede6/NOTICE.txt): ghi nhận Java Hamcrest; phân loại test-only, không dùng làm bằng chứng về gói release.
- [Morphe NOTICE](https://github.com/MorpheApp/morphe-manager/blob/f0426d58b56198504f46bda59714235fb1237d7d/NOTICE): ghi nhận lịch sử, yêu cầu nhận diện phiên bản sửa đổi và không cấp quyền nhãn hiệu. Không đóng gói các đoạn mã ở mục (c) trong candidate hiện tại.

---

## Danh sách kiểm tra trước phát hành (Action items)

- [ ] Xác nhận giấy phép chính thức của repository NotePay và thêm tệp `LICENSE` vào thư mục gốc (chưa có trong main đã kiểm tra).
- [x] Bỏ bốn primitive được nêu ở mục (c) khỏi candidate #80 `65e6553`; giữ đối chiếu lịch sử. Việc này không thay thế nghiệm thu chức năng và không đóng các gap phân phối khác.
- [ ] Xem xét cung cấp màn hình "Giấy phép mã nguồn mở" hoặc đóng gói `THIRD_PARTY_NOTICES.md` vào release do `app/build.gradle.kts` loại bỏ `META-INF/LICENSE*` và `META-INF/NOTICE*`.
- [ ] Hoàn tất kiểm tra dependency gián tiếp (transitive dependencies) bằng công cụ Gradle license report trên CI có truy cập Maven Central đầy đủ.
- [ ] Xử lý quyền sử dụng 42 logo ngân hàng PNG, hình Google G và wordmark/emblem VietQR/NAPAS do app vẽ theo [THIRD_PARTY_ASSETS.md](THIRD_PARTY_ASSETS.md); đã xác minh đúng nguồn Inter v4.1, còn Fraunces và phân phối NOTICE trong artifact thực tế.
- [ ] Xác minh lại nguồn gốc ý tưởng ForumFlash nếu nhóm có liên kết/tài liệu nội bộ (hiện trạng: **`Chưa xác minh`**).

---

## Cập nhật đối chiếu nguồn và artifact

Xem [PROVENANCE_FOLLOWUP_97.md](PROVENANCE_FOLLOWUP_97.md) để biết exact main/candidate, font Inter khớp byte, các binary Maven/POM thực tế và NOTICE còn thiếu. Không coi kiểm kê một phần là toàn bộ dependency graph hoặc giấy phép phân phối.

## Bằng chứng kiểm tra chưa chạy

- Không chạy Gradle build / Detekt / Unit Test cục bộ vì đây là thay đổi tài liệu thuần túy (`docs/THIRD_PARTY_NOTICES.md`) và không chỉnh sửa mã Kotlin/Gradle/XML; đồng thời Maven Central trên môi trường audit trả `HTTP 429` nên chưa sinh báo cáo transitive dependency graph tự động.
- Workflow `.github/workflows/android.yml` có cấu hình `paths-ignore` cho `docs/**` và `**.md`, nên các job Android CI sẽ được bỏ qua tự động cho PR chỉ chứa tài liệu.

### Current exact package inventory (distribution HOLD)

See [the current provenance follow-up](PROVENANCE_FOLLOWUP_97.md#current-main-and-actual-package-inventory-plan-distribution-hold). This CI inventory records exact graph and actual unsigned package metadata, not legal clearance. Source notice documents and the Inter OFL reference in this repository do not by themselves establish an accessible notice in the distributed APK/AAB.
