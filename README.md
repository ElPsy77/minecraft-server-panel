# BlockPanel AWS — веб-панель для Minecraft-сервера (Paper 26.3, Java + Bedrock)

24/7 веб-панель на бесплатном хостинге **Cloudflare Pages** для управления сервером **Paper 26.3** на **AWS Free Tier (`m7i-flex.large`)** с режимом сна **`$0.00/ч`**, пробуждением через **AWS Lambda**, обязательным кроссплеем **ПК (Java) + Телефон (Bedrock через Geyser/Floodgate)**, сохранением готового спавна и входом **строго по одному паролю**.

## Архитектура и структура репозитория

- `web/` — фронтенд консоли (HTML/CSS/JS без сборщика, адаптивный для ПК и телефонов).
- `functions/api/[[path]].js` — серверный прокси на **Cloudflare Pages Functions**:
  - вход только по паролю (`PBKDF2-SHA256`), подписанная `HttpOnly; Secure; SameSite=Lax` cookie, rate-limit `5 попыток / 15 мин` и CSRF-защита;
  - пробуждение/статус EC2 через **AWS Lambda**;
  - проксирование запросов и потоковая загрузка `.jar` (до 100 МБ) к AWS-агенту с `X-Panel-Secret`.
- `aws-agent/panel_agent.py` — лёгкий Linux-агент на стандартном Python 3 (`~15–20 МБ ОЗУ` вместо второй JVM): метрики RAM/Swap/CPU/диска и веса мира, управление `minecraft.service`, отложенный стоп/усыпление EC2, режим обслуживания (до 2 ч), очередь плагинов с ZIP-проверкой и чтение `latest.log`.
- `BlockPanel/` — Paper-плагин (`BlockPanel-2.0.0.jar`, Gradle 8.8 / Paper API `1.21.11`, совместим с Paper 26.3 / Java 25). Слушает строго `127.0.0.1:8766`, определяет Bedrock-игроков (`Floodgate`), хранит преддобавленных игроков (`pending-*`) и отдаёт `/api/metrics`.
  - `BlockPanel/FabricBridge/` — оставлен в репозитории как архивный legacy-код (не используется в AWS-панели).
- `deploy/lambda/` — функция пробуждения **AWS Lambda** (`ec2_controller.py`) и IAM-политика (`iam-policy.json`).
- `deploy/aws/` — `Caddyfile`, `systemd`-юниты (`minecraft.service`, `panel-agent.service`, `ddns-update.service`, `mc-autostop.timer`), `sudoers-blockpanel`, `mc-autostop.sh` и полная инструкция [**DEPLOY_AWS.md**](deploy/aws/DEPLOY_AWS.md).
- `scripts/hash_password.mjs` — генератор `PANEL_PASSWORD_HASH` и случайных секретов для Cloudflare Pages / AWS.
- `scripts/dev_preview.mjs` — локальный стенд превью (`web/` + реальный `functions/api/[[path]].js` + реальный `panel_agent.py` + mock Paper/Lambda).
- `tests/` — автотесты Python (`unittest`) и Node.js (`node --test`).

## Локальный запуск и проверка

```bash
# 1. Сборка и JUnit-тесты Paper-плагина (BlockPanel-2.0.0.jar)
gradle -p BlockPanel test jar

# 2. Юнит-тесты AWS Lambda и Python-агента
python3 -m unittest discover -s tests -v

# 3. Тесты Cloudflare Pages Functions и E2E-превью
node --test tests/*.test.mjs

# 4. Проверка скрипта авто-усыпления
bash -n deploy/aws/mc-autostop.sh

# 5. Запуск локального превью в браузере (пароль: aws-panel-demo-2026)
node scripts/dev_preview.mjs
```

## Секреты и миры

Миры, резервные копии, `.jar`-файлы, ключи, `.env` и локальные конфиги сервера исключены через `.gitignore`. Подробная пошаговая инструкция по переносу вашей готовой карты со спавном, настройке swap, `ufw`, Geyser/Floodgate, Caddy, Lambda и Cloudflare Pages находится в [`deploy/aws/DEPLOY_AWS.md`](deploy/aws/DEPLOY_AWS.md).
