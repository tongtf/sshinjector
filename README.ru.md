# SSHInjector

<div align="center">

**🌐 Языки:** [中文](README.md) · [English](README.en.md) · [Русский](README.ru.md)

</div>

<p align="center">
  <img src="docs/images/icon.png" width="120" height="120" alt="SSHInjector">
</p>

<div align="center">
  <img src="https://img.shields.io/badge/Android-13%2B-green.svg?style=flat-square&logo=android" alt="Android 13+">
  <img src="https://img.shields.io/badge/version-1.3.7-blue.svg?style=flat-square" alt="v1.3.7">
  <img src="https://img.shields.io/badge/License-MIT-yellow.svg?style=flat-square" alt="MIT License">
</div>

<div align="center">
  <h3>🔐 Направьте трафик телефона через свой сервер</h3>
  <p>Android 13+ · без root · только выбранные приложения, через SSH</p>
</div>

---

## 👋 Впервые здесь?

> Пошаговая инструкция: **[docs/QUICKSTART.ru.md](docs/QUICKSTART.ru.md)**.

1. **Установите**: скачайте `sshinjector-1.3.7-arm64-v8a-release.apk` из
   [Releases](https://github.com/tongtf/sshinjector/releases) (для 32-битных — `armeabi-v7a`).
2. **Добавьте сервер**: Настройки → Управление серверами → «+» → **Мастер настройки**.
   Укажите хост/SSH-порт и пользователя с root/sudo; приложение создаст ключ и настроит сервер.
3. **Выберите приложения (необязательно)**: Настройки → Белый список.
4. **Подключитесь**: нажмите «Подключить» и разрешите VPN. Дождитесь **Подключено** —
   это значит, что сквозная проверка прошла, а не просто «туннель создан».

> «+» на главном экране — **ручное добавление**; мастер находится в списке серверов.

---

## ✅ Кому подходит

- Хотите выпускать трафик телефона через **свой VPS**, а не публичный прокси.
- Нужен **TCP**-прокси (HTTP/HTTPS, SSH, большинство приложений).
- Нужна маршрутизация по приложению/домену или распределение по нескольким серверам.
- Нужна статистика по доменам и управление списками блокировки/прокси.

## ⚠️ Кому не подходит

- **UDP-ретрансляция** (QUIC, HTTP/3, игры): прокси только TCP; не-DNS UDP отбрасывается.
- Нет сервера с доступом по SSH (или `AllowTcpForwarding` выключен).
- Нужен «готовый VPN без сервера».

---

## ✨ Возможности

| Функция | Что даёт |
|---|---|
| **Мастер настройки сервера** | Создаёт отдельный аккаунт, разворачивает ключ, усиливает sshd (OpenSSH / dropbear / OpenWrt) |
| **Только выбранные приложения** | Белый список; остальные — напрямую. Пустой список → прямое подключение |
| **IPv4/IPv6 + удалённый DNS** | Домены резолвятся на сервере, меньше утечек DNS |
| **Мульти-выходы** | Маршрутизация по приложению/домену/IP/порту до 5 серверов |
| **Статистика доменов** | Соединения/трафик/приложение по домену; предложения применяются после проверки |
| **Профили ресурсов** | LITE/DAY/BULK, лимиты на приложение |
| **Проверка здоровья** | Каждые 15 с сквозная проверка с указанием шага сбоя |
| **Экспорт логов** | Логи в `Download/` со снимком данных и сводкой сбоев |
| **Автозапуск** | Запоминает последний сервер (с учётом ограничений ОС) |

---

## 🔍 Как это работает

```
Приложения → VPN (TUN) → встроенный SOCKS5 → SSH-туннель → ваш сервер → Интернет
```

- Root на телефоне не нужен; используется официальный `VpnService`.
- Приватные ключи остаются в Android Keystore (опционально биометрия).
- Серверный аккаунт `sshproxy`: без shell, только ключ, chroot (OpenSSH).

Внутреннее устройство: [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) или Wiki
[Diagrams](https://github.com/tongtf/sshinjector/wiki/Diagrams).

---

## ❓ FAQ

**Нужен ли root на телефоне?**  
Нет. Root/sudo нужен только **на сервере** для мастера настройки.

**Поддерживается ли HTTP/3 / QUIC / игры?**  
Нет UDP-ретрансляции. DNS обрабатывается; остальной UDP отбрасывается и учитывается.

**Пишет «Подключено», но сайты не открываются?**  
Смотрите **Ошибка · <шаг>**. Сбой проверки только меняет статус, соединение не рвётся.

**Загрузки Play зависают, а сайты работают?**  
Возможно, с сервера недоступен IPv4-сегмент CDN и `/etc/gai.conf` форсирует IPv4.
См. [docs/USER_GUIDE.md §8](docs/USER_GUIDE.md#8-故障排查) (китайский).

**Статистика сохраняется или отправляется?**  
Нет. Данные живут в памяти сессии; только применение предложения пишет локальный список.

---

## 🆘 Проблемы

1. Посмотрите шаг в статусе.
2. Настройки → Логи → экспорт в `Download/` (включите DEBUG).
3. [GitHub Issues](https://github.com/tongtf/sshinjector/issues): приложите шаг, снимок данных,
   сводку сбоев.

---

## 🔒 Безопасность

- Сгенерированные ключи хранятся в Android Keystore и не экспортируются; импортированные — AES-256-GCM.
- TOFU-проверка host key; при смене отпечатка соединение отклоняется.
- Минимальные права серверного аккаунта: без shell, только ключ, chroot (OpenSSH).

---

## 🛠 Разработчикам

Сборка/архитектура/тесты/релиз: **[docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md)**.
Источник истины: **[AGENTS.md](AGENTS.md)**.

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

- 806 JVM-тестов; ratchet покрытия, ночные instrumented-тесты, mutation smoke
  (`docs/specs/2026-11-30-test-coverage-plan.md`).
- Wiki: [Developer Guide](https://github.com/tongtf/sshinjector/wiki/Developer-Guide) ·
  [Testing](https://github.com/tongtf/sshinjector/wiki/Testing).

---

## 📚 Документация

| Документ | Содержание |
|---|---|
| [docs/QUICKSTART.ru.md](docs/QUICKSTART.ru.md) | Быстрый старт за 5 минут |
| [docs/USER_GUIDE.md](docs/USER_GUIDE.md) | Полное руководство (китайский) |
| [docs/server-setup.md](docs/server-setup.md) | Ручная настройка сервера, идемпотентность, откат |
| [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) | Сборка, архитектура, тесты, релиз |
| [Wiki](https://github.com/tongtf/sshinjector/wiki) | Мульти-выходы, статистика, профили, траблшутинг |

---

## 📄 Лицензия

MIT License · Copyright (c) 2024 SSHInjector Contributors

## 🙏 Благодарности

[mwiede/jsch](https://github.com/mwiede/jsch) · [dnsjava](https://github.com/dnsjava/dnsjava) ·
[Android VPN Toy](https://github.com/android/networking-samples) ·
[SocksDroid](https://github.com/6b6b6b/socksdroid)

---

<div align="center">
  <sub>Built with ❤️ for Android 13+ | <a href="https://github.com/tongtf/sshinjector">GitHub</a> | <a href="https://github.com/tongtf/sshinjector/issues">Issues</a></sub>
</div>
