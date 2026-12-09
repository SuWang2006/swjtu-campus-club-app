# Local Asset Attribution and Licensing Ledger (Spec S15)

In compliance with project specification rule S15, this application makes zero runtime requests to external university pages, font CDNs, or JavaScript CDNs. Every visual, typographic, and geometric asset is stored locally under `server/resources/static/` and served by Ktor.

## 1. SWJTU Xipu Campus Cartography and Reference Photographs

| Local Path | Subject | Source Domain and Attribution |
| :--- | :--- | :--- |
| `static/assets/map/xipu_gameboard_tex.jpg` | Cleaned 2023 Xipu Campus Master Plan ground texture | Adapted for educational coursework from Southwest Jiaotong University Office of Capital Construction and Planning (`jjgh.swjtu.edu.cn`, 2023 Xipu Campus Master Plan) |
| `static/assets/photos/real_library.jpg` | SWJTU Xipu Campus Library crescent facade | Southwest Jiaotong University / Wikimedia Commons educational campus archive |
| `static/assets/photos/real_x3_leeds.jpg` | Building 3 (SWJTU-Leeds Joint School) | SWJTU-Leeds Joint School official campus introduction (`leeds.swjtu.edu.cn`) |
| `static/assets/photos/real_gym.jpg` | Xipu Flying Saucer Gymnasium | Southwest Jiaotong University campus facilities archive (`swjtu.edu.cn`) |
| `static/assets/photos/real_innovation.jpg` | Student Innovation and Maker Center | Southwest Jiaotong University campus archive (`swjtu.edu.cn`) |
| `static/assets/photos/real_locomotive.jpg` | Locomotive Park steam locomotive plaza | Southwest Jiaotong University Locomotive Museum archive (`swjtu.edu.cn`) |
| `static/assets/photos/real_south_gate.jpg` | Xipu South Gate historic stone arch | Southwest Jiaotong University campus heritage archive (`swjtu.edu.cn`) |

## 2. Activity Cover Artwork

Square editorial illustrations under `static/assets/covers/` (`cover_guitar.jpg`, `cover_acm.jpg`, `cover_bball.jpg`, `cover_zine.jpg`, `cover_vinyl.jpg`) were generated offline specifically for this coursework repository and carry no third-party copyright restrictions.

## 3. Bundled Fonts and Vendor Libraries

| Local Path | Package | License |
| :--- | :--- | :--- |
| `static/assets/fonts/InterVar.ttf` | Inter Variable (`rsms/inter`) | SIL Open Font License 1.1 |
| `static/assets/fonts/NotoSansSC-*.otf` | Noto Sans CJK SC (`notofonts`) | SIL Open Font License 1.1 |
| `static/assets/fonts/NotoSerif*.ttf` | Noto Serif (`notofonts`) | SIL Open Font License 1.1 |
| `static/assets/vendor/three.min.js` | Three.js WebGL Engine (`mrdoob/three.js`) | MIT License |

## 4. Login Campus Illustration

- `static/assets/photos/login-xipu-west.jpg` is [西南交大犀浦校区新西门 20230630 01.jpg](https://commons.wikimedia.org/wiki/File:%E8%A5%BF%E5%8D%97%E4%BA%A4%E5%A4%A7%E7%8A%80%E6%B5%A6%E6%A0%A1%E5%8C%BA%E6%96%B0%E8%A5%BF%E9%97%A8_20230630_01.jpg) by Kcx36, licensed under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). The bundled copy was resized and recompressed. The photograph was used as architectural reference for the generated West Gate line art in `static/assets/login-campus-line-art.webp`, which is supplied under CC BY-SA 4.0.
