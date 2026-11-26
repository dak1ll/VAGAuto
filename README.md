# UnknownAuto (форк dak1ll/VAGAuto)

[![Download APK](https://img.shields.io/github/v/release/dak1ll/VAGAuto?label=download%20APK&logo=android&color=success)](https://github.com/dak1ll/VAGAuto/releases/latest)

Открытый автономный установщик, который позволяет устанавливать **самостоятельно собранные или сторонние Android Auto-приложения** (включая **[AnyAuto (`dak1ll/AnyVAGAuto`)](https://github.com/dak1ll/AnyVAGAuto)**) так, чтобы система считала их установленными из **Google Play** — прямо на телефоне, **без компьютера** (Android 11+). Без рекламы, аккаунтов и аналитики.

Это русскоязычный и расширенный форк проекта [GitMag/UnknownAuto](https://github.com/GitMag/UnknownAuto) под лицензией **MIT** (см. раздел [Лицензия и благодарности](#лицензия-и-благодарности)).

**[Скачать последний релиз (`UnknownAuto-*.apk`)](https://github.com/dak1ll/VAGAuto/releases/latest)**

<p align="center"><img src="docs/screenshot.png" alt="Экран UnknownAuto" width="300"></p>

---

## Перед установкой (ВАЖНО)

1. **Удалите оригинальный `GitMag/UnknownAuto`, если он был установлен ранее.**
   У этого форка **другой ключ подписи**, поэтому Android не позволит обновить оригинальный APK поверх — сначала удалите старую версию `UnknownAuto`, затем установите сборку из этого форка.
2. **Использование без root (через Shizuku):**
   - Для установки приложений с меткой Google Play без ПК используется **[Shizuku](https://shizuku.rikka.app/)** ([GitHub Releases](https://github.com/RikkaApps/Shizuku/releases/latest)) или его форк **[Shevery](https://github.com/HmnDev-Tech/shevery)**, запущенный через *Беспроводную отладку* (на Android 11+).
   - Если вы ставите форк **[AnyAuto (`dak1ll/AnyVAGAuto`)](https://github.com/dak1ll/AnyVAGAuto)**, не забудьте предварительно удалить и оригинальный `GitMag/AnyAuto`, а затем устанавливать `AnyAuto-*.apk` **через `UnknownAuto`**.
   - Подробную инструкцию по автозапуску Shizuku/Shevery без root (и чек-лист для Xiaomi / HyperOS / MIUI) см. в руководстве репозитория `AnyVAGAuto`: `docs/shizuku-autostart-ru.md`.

---

## Зачем это нужно и как работает

Android Auto отказывается запускать приложения на базе Car App Library, если Android не зафиксировал, что приложение **установлено из Google Play** (`com.android.vending`). Переключатель «Неизвестные источники» в настройках разработчика Android Auto это ограничение не снимает.

`UnknownAuto` использует права `shell` (UID `2000`) через **Shizuku**, чтобы запустить системный установщик пакетов с атрибуцией Google Play.

- **Один APK:** работает без root на любом совместимом Android-устройстве (через Shizuku + системный установщик; на некоторых прошивках Android 17 метка сохраняется при обычном запуске системного установщика — `UnknownAuto` автоматически пробует оба варианта).
- **Разделённые `.xapk` (split APK) с root:** `UnknownAuto` создаёт сессию установки от имени Google Play (`su <play-uid> pm install-create -i com.android.vending`) и размещает файлы OBB.
- **Разделённые `.xapk` (split APK) БЕЗ root:** см. улучшение ниже (`SplitMerger`).

---

## Улучшения форка по сравнению с оригинальным GitMag/UnknownAuto

1. **Полная русская локализация интерфейса (`res/values-ru/strings.xml`):**
   - Переведены все кнопки, статусные баннеры, диалоги, подробный журнал установки и сводки `.xapk`.
   - В `build.sh` и `build-win.py` добавлена полноценная компиляция ресурсов `res/` через `aapt2`.
2. **Офлайн-объединение split XAPK без root (`SplitMerger` — «Объединить в 1 APK (смена подписи)»):**
   - Без root Android не позволяет выдать мульти-APK сессии метку Google Play.
   - В форке добавлена кнопка и диалог выбора: объединить базовый APK и нужные сплиты (с помощью `ARSCLib`) в **один APK**, переподписать его локальным ключом устройства (`apksig`, схемы v1/v2/v3 с 4K-выравниванием нативных библиотек) и сразу установить полученный единый APK через Shizuku **с меткой Google Play**.

### Честные ограничения объединения со сменой подписи

- **Смена ключа разработчика:** объединённый APK подписывается локальным ключом устройства, а не ключом исходного автора. Если это приложение уже установлено на телефоне, перед установкой его придётся **удалить** (данные приложения при этом будут потеряны).
- **Проверка подписи / целостности:** приложения со строгой проверкой подписи разработчика или анти-тампером могут отказаться запускаться после переподписи.
- **Файлы OBB без root:** переподписанный единый APK получает метку Google Play, но без root система не даёт стороннему приложению записывать OBB-файлы в защищённый каталог `/Android/obb/<пакет>`.

---

## Быстрое использование

1. Установите `UnknownAuto` и выдайте разрешение **Установка из неизвестных источников** по запросу.
2. Установите и запустите **Shizuku** (или **Shevery**) через *Беспроводную отладку* на Wi-Fi (при первом обращении выберите **Разрешать всегда**).
3. Нажмите **Выбрать APK или XAPK…** и выберите нужный файл `.apk` или `.xapk`.
4. Нажмите **Установить для Android Auto** (для split `.xapk` без root при необходимости выберите **Объединить в 1 APK (смена подписи)**).
5. Подтвердите системное окно установки и убедитесь, что сверху появился зелёный баннер `✔ ... Android Auto примет его`.

---

## Сборка и тестирование из исходников (без Gradle)

Используются стандартные инструменты Android SDK (`platforms;android-35` и `build-tools;35.0.0`) и JDK 17. При первой сборке зависимости (`Shizuku API`, `ARSCLib`, `apksig`) скачиваются в `libs/`.

### Linux / macOS
```sh
./build.sh            # собрать unknownauto.apk
./build.sh install    # собрать, установить через adb install -r и запустить
```

### Windows (PowerShell, из корня `aa-mod`)
```powershell
python build-win.py unknownauto --verify
```

### Модульные тесты (JUnit 4)
Тест объединения и верификации APK v2 находится в `test/com/mag/unknownauto/SplitMergerTest.java`:
```sh
# После ./build.sh (или python build-win.py unknownauto --verify):
javac --release 17 -encoding UTF-8 \
  -classpath "build/classes:libs/*:$ANDROID_HOME/platforms/android-35/android.jar:build/test-libs/junit-4.13.2.jar:build/test-libs/hamcrest-core-1.3.jar" \
  -d build/test test/com/mag/unknownauto/SplitMergerTest.java
java -cp "build/test:build/classes:libs/*:$ANDROID_HOME/platforms/android-35/android.jar:build/test-libs/junit-4.13.2.jar:build/test-libs/hamcrest-core-1.3.jar" \
  org.junit.runner.JUnitCore com.mag.unknownauto.SplitMergerTest
```

### GitHub Actions CI и релизы (`.github/workflows/release.yml`)

Для публикации релизов по тегам `v*` (ассет **`UnknownAuto-${{ github.ref_name }}.apk`**) настройте в репозитории **4 секрета GitHub Actions**:
- `KEYSTORE_B64` — keystore-файл в Base64.
- `KS_PASS` — пароль хранилища ключей.
- `KEY_ALIAS` — alias ключа подписи.
- `KEY_PASS` — пароль ключа подписи.

На PR и push в ветки при отсутствии секретов CI собирает и проверяет APK с временным dev-ключом. На тегах `refs/tags/v*` сборка **намеренно завершается ошибкой без `KEYSTORE_B64`**, чтобы одноразовые ключи никогда не попадали в официальные релизы.

---

## Лицензия и благодарности

- Оригинальный проект: **[GitMag/UnknownAuto](https://github.com/GitMag/UnknownAuto)** (Copyright © 2026 GitMag), распространяется под лицензией **[MIT](LICENSE)**.
- Используемые библиотеки:
  - **Shizuku API** (`dev.rikka.shizuku`) — Apache-2.0
  - **[ARSCLib](https://github.com/REAndroid/ARSCLib)** (`io.github.reandroid:ARSCLib`) — Apache-2.0
  - **Android `apksig`** (`com.android.tools.build:apksig`) — Apache-2.0
- Проект не аффилирован с Google, Android Auto, Shizuku или AA Enabler.
