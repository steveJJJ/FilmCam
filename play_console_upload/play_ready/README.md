# Relic Cam — Play Console 上传素材包

直接对应 Play Console 各字段，按文件名上传即可。

| 文件 | 尺寸 | Play Console 字段 |
|---|---|---|
| `icon_hires_512.png` | 512×512 | **App icon（高分图标）** |
| `feature_graphic_1024x500.png` | 1024×500 | **Feature graphic（特色图）** |
| `01_camera_1080x2160.png` | 1080×2160 (2:1) | **Phone screenshots（手机截图 1/3）— 取景器/拍摄** |
| `02_gallery_1080x2160.png` | 1080×2160 (2:1) | **Phone screenshots（手机截图 2/3）— 胶片相册** |
| `03_developed_photo_1080x2160.png` | 1080×2160 (2:1) | **Phone screenshots（手机截图 3/3）— 冲洗后的胶片照** |

## 说明
- 截图均来自真机（S25U）实拍，已处理成 Play 要求的 2:1 比例（黑边补足，UI 完整保留）。
- 上传应用包用工程里的 `app/build/outputs/bundle/release/app-release.aab`（已签名）。
- 表单逐字段填写指南见上一层 `PLAY_CONSOLE_CHECKLIST.md`。

---

## `screenshots_v2/` — 8 张完整手机截图（2026-12-12 新增样片展示）

Play 单个设备类型最多 8 张，这套正好占满。**按文件名顺序上传**。

| 文件 | 内容 | 卖点 |
|---|---|---|
| `01_camera_1080x2160.png` | 取景器（沿用旧图） | 拍摄界面 |
| `02_gallery_1080x2160.png` | 胶片相册（沿用旧图） | 一卷 36 张的胶卷管理 |
| `03_developed_photo_1080x2160.png` | 冲洗成片（沿用旧图） | 胶片边框 + 边码 |
| `04_portra400_architecture_1080x2160.png` | 竖构图蓝天玻璃建筑 | 画质与通透色彩 |
| `05_frame_ektachrome_hp5_1080x2160.png` | 同一建筑：彩色反转片 + 黑白 | 胶片边框、黑白配方 |
| `06_night_cinestill_dusk_1080x2160.png` | 夜景霓虹 + 暮色水岸 | 夜景与高感、CineStill 800T |
| `07_recipe_compare_1080x2160.png` | 同一场景三种胶片对比 | 胶片 × 相纸双层配方 |
| `08_gold200_foliage_1080x2160.png` | 竖构图黄叶蓝天 | 日常色彩 |

### 样片来源（均为本机 `DCIM/FilmCam/` 真实成片，未做任何调色）
| 截图 | 胶片 / 相纸 | 拍摄日期 |
|---|---|---|
| 04 | Kodak Portra 400 / Kodak Portra Endura | 2026-11-02 |
| 05 上 | Kodak Ektachrome 100 / Kodak Endura Premier | 2026-11-04 |
| 05 下 | Ilford HP5 Plus 400 / Ilford Multigrade IV RC | 2026-11-04 |
| 06 上 | CineStill 800T / Kodak Endura Premier | 2026-11-28 |
| 06 下 | Kodak Gold 200 / Kodak Endura Premier | 2026-11-28 |
| 07 ×3 | Fujifilm Velvia 100、Kodak Portra 160、Kodak Ektar 100 | 2026-11-11 |
| 08 | Kodak Gold 200 / Kodak Endura Premier | 2026-11-24 |

### 版式
- 纯黑底 + 顶部 `RELIC CAM` 字标（各语言下 App 名一致，不引入需本地化的文案）。
- 照片下方只标 **胶片名 + 相纸名**，取自成片 EXIF 的 `ImageDescription`
  （`film=… print=…`），语言中立且不夸大。
- 颜色取自机身主题：`#E8E4DA` 正文、`#8A8A8E` 次要、`#FFC100` 强调、`#2E2E2E` 描边。
- 字体 Consolas（等宽），呼应胶片边码。
- **不含任何人像**（用户 2026-12-12 明确要求）。
