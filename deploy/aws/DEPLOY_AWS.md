# Развёртывание BlockPanel AWS (Paper 26.3 + Java/Bedrock Crossplay)

Пошаговая инструкция для `m7i-flex.large` (`2 vCPU`, `7.6 GiB RAM`, `24–25 GB NVMe SSD`, Ubuntu) с бесплатным хостингом панели на **Cloudflare Pages** (`*.pages.dev`), автоматическим HTTPS через **DuckDNS + Caddy** и усыплением EC2 за **`$0.00/ч`**.

---

## 1. Память и Swap (защита от OOM)

Поскольку на `m7i-flex.large` сейчас `Swap: 0`, создаём страховочный swap `2 ГБ` и снижаем кучу Paper до `-Xms5G -Xmx5G` (оставляем `~2.6 ГБ` нативной памяти JVM, Geyser, Caddy, Python-агенту и ОС):

```bash
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
echo 'vm.swappiness=10' | sudo tee /etc/sysctl.d/99-mc-swap.conf
sudo sysctl -p /etc/sysctl.d/99-mc-swap.conf
```

---

## 2. Сеть: AWS Security Group и `ufw`

В **AWS Console → EC2 → Security Groups** и в `ufw` откройте **только нужные порты**:

| Порт / протокол | Зачем |
| :--- | :--- |
| `22/tcp` | SSH (только для вас) |
| `25565/tcp` | Minecraft **Java Edition** (ПК) |
| `19132/udp` | Minecraft **Bedrock Edition** (телефон, Geyser) |
| `19132/tcp` | Подключение Bedrock через Geyser NetherNet |
| `443/tcp` | Caddy HTTPS API (проверяет `X-Panel-Secret`) |
| `80/tcp` | Автоматический выпуск SSL-сертификата Let's Encrypt |

```bash
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow 22/tcp
sudo ufw allow 25565/tcp
sudo ufw allow 19132/udp
sudo ufw allow 19132/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
```

Порты `8765` (Python-агент) и `8766` (Paper-плагин) слушают строго `127.0.0.1` и наружу **не открываются**.

---

## 3. Загрузка вашей готовой карты со спавном

1. Остановите сервер перед заменой мира:
   ```bash
   sudo systemctl stop minecraft.service
   ```
2. Загрузите папку с готовым миром с вашего компьютера в `/home/ubuntu/mc/world`:
   ```bash
   rsync -avz --progress ./МОЙ_МИР/ ubuntu@<IP_EC2>:/home/ubuntu/mc/world/
   ```
   > Если Paper уже успел сгенерировать временный мир при первом запуске, предварительно удалите старый `/home/ubuntu/mc/world` или добавьте флаг `--delete` к `rsync`, чтобы старые файлы регионов не смешались с вашим спавном.
3. Проверьте права и наличие `level.dat`:
   ```bash
   ls -la /home/ubuntu/mc/world/level.dat
   sudo chown -R ubuntu:ubuntu /home/ubuntu/mc/world
   ```
4. В `/home/ubuntu/mc/server.properties` убедитесь, что задано `level-name=world` (и рекомендуемые для 2 vCPU / 100 ГБ трафика значения `view-distance=8`, `simulation-distance=6`).
5. После первого запуска задайте границу мира и предгенерируйте чанки **вокруг координат вашего спавна** через **Chunky** (на время генерации включите в панели **«Режим обслуживания (2 ч)»**, чтобы авто-усыпление не выключило EC2):
   ```text
   worldborder center <X_СПАВНА> <Z_СПАВНА>
   worldborder set 8000
   chunky world world
   chunky center <X_СПАВНА> <Z_СПАВНА>
   chunky radius 4000
   chunky start
   ```

---

## 4. Кроссплей ПК (Java) + Телефон (Bedrock)

1. Скачайте актуальные **Geyser-Spigot.jar**, **floodgate-spigot.jar** (совместимые с Paper 26.3) и **Chunky.jar** в `/home/ubuntu/mc/plugins/` (либо загрузите через вкладку **«Сервер»** в веб-панели).
2. После первого запуска настройте `/home/ubuntu/mc/plugins/Geyser-Spigot/config.yml`:
   ```yaml
   bedrock:
     address: 0.0.0.0
     port: 19132
     clone-remote-port: false
   remote:
     address: 127.0.0.1
     port: 25565
     auth-type: floodgate
   ```
3. Если используете `online-mode=false` + **AuthMeReloaded** или **LibreLogin**, включите интеграцию с **Floodgate**, чтобы игрокам с телефона (с префиксом `.` в нике) не приходилось регистрироваться вручную и их лицензионный Xbox-аккаунт защищался автоматически.
4. Игроки с ПК подключаются к `<ваш-поддомен>.duckdns.org:25565`, с телефона — адрес `<ваш-поддомен>.duckdns.org`, порт `19132`.

---

## 5. Секреты, `BlockPanel-2.0.0.jar`, Python-агент, Caddy и `systemd`

1. На своём ПК сгенерируйте хэш пароля и секреты (без сохранения пароля в `~/.bash_history`):
   ```bash
   read -rsp "Пароль панели: " PANEL_PW && echo && node scripts/hash_password.mjs "$PANEL_PW"; unset PANEL_PW
   ```
   Сохраните значения `PANEL_PASSWORD_HASH`, `SESSION_SIGNING_KEY`, `AGENT_SHARED_SECRET`, `LAMBDA_SECRET`, а также придумайте отдельный случайный `PLUGIN_API_TOKEN`.

2. Соберите Paper-плагин (в этом репозитории):
   ```bash
   gradle -p BlockPanel test jar
   # Результат: BlockPanel/build/libs/BlockPanel-2.0.0.jar
   ```
   Скопируйте `BlockPanel-2.0.0.jar` в `/home/ubuntu/mc/plugins/`.

3. Установите Python-агент и **раздельные файлы секретов** (`root:root`, `chmod 600` — `systemd` читает `EnvironmentFile=` от `root` до сброса прав на `User=`):
   ```bash
   sudo mkdir -p /opt/blockpanel /etc/blockpanel
   sudo cp aws-agent/panel_agent.py deploy/aws/mc-autostop.sh /opt/blockpanel/
   sudo chmod +x /opt/blockpanel/panel_agent.py /opt/blockpanel/mc-autostop.sh

   # Сверьте состав переменных по шаблону deploy/aws/agent.env.example и создайте 4 файла:
   # 1) /etc/blockpanel/minecraft.env — BLOCKPANEL_API_TOKEN (для minecraft.service)
   # 2) /etc/blockpanel/agent.env     — MC_ROOT, MC_SERVICE, AGENT_BIND, AGENT_PORT, PLUGIN_API_URL,
   #                                    ALLOW_SYSTEM_ACTIONS, AGENT_SHARED_SECRET, PLUGIN_API_TOKEN (для panel-agent.service)
   # 3) /etc/blockpanel/caddy.env     — DUCKDNS_DOMAIN, AGENT_SHARED_SECRET (для caddy.service)
   # 4) /etc/blockpanel/ddns.env      — DUCKDNS_SUBDOMAIN, DUCKDNS_TOKEN (для ddns-update.service)
   sudo nano /etc/blockpanel/minecraft.env
   sudo nano /etc/blockpanel/agent.env
   sudo nano /etc/blockpanel/caddy.env
   sudo nano /etc/blockpanel/ddns.env
   sudo chown root:root /etc/blockpanel/*.env
   sudo chmod 600 /etc/blockpanel/*.env

   sudo cp deploy/aws/sudoers-blockpanel /etc/sudoers.d/blockpanel
   sudo chmod 440 /etc/sudoers.d/blockpanel
   sudo visudo -cf /etc/sudoers.d/blockpanel
   ```
   > **Примечание по изоляции `sudo` на AWS Ubuntu AMI:** по умолчанию образ Ubuntu содержит `/etc/sudoers.d/90-cloud-init-users` с правом `ubuntu ALL=(ALL) NOPASSWD:ALL`. Для строгой изоляции минимальных привилегий создайте отдельного системного пользователя `blockpanel` (с доступом к `/home/ubuntu/mc` через группу), укажите его в `panel-agent.service` и замените `ubuntu` на `blockpanel` в `/etc/sudoers.d/blockpanel`.

4. Установите **Caddy** и `systemd`-юниты:
   ```bash
   sudo cp deploy/aws/Caddyfile /etc/caddy/Caddyfile
   sudo cp deploy/aws/systemd/*.service deploy/aws/systemd/*.timer /etc/systemd/system/
   # Добавьте EnvironmentFile=/etc/blockpanel/caddy.env в override для caddy.service:
   sudo mkdir -p /etc/systemd/system/caddy.service.d
   printf '[Service]\nEnvironmentFile=/etc/blockpanel/caddy.env\n' | sudo tee /etc/systemd/system/caddy.service.d/env.conf
   sudo systemctl daemon-reload
   sudo systemctl enable --now ddns-update.service caddy.service panel-agent.service minecraft.service mc-autostop.timer
   ```

---

## 6. AWS Lambda (пробуждение EC2 за `$0`)

1. Создайте функцию **AWS Lambda** (Python 3.12, регион вашего EC2) и вставьте код из `deploy/lambda/ec2_controller.py`.
2. Добавьте к IAM-роли функции политику из `deploy/lambda/iam-policy.json` (подставьте `REGION`, `ACCOUNT_ID` и `INSTANCE_ID`).
3. Задайте переменные окружения Lambda:
   - `INSTANCE_ID` — ID вашего EC2-инстанса (`i-...`)
   - `LAMBDA_SECRET` — значение из шага 5.1
4. Включите **Function URL** с `Auth type: NONE` (доступ защищён криптографическим заголовком `X-Lambda-Secret` и `hmac.compare_digest`).

---

## 7. Бесплатный хостинг панели на Cloudflare Pages

1. Подключите репозиторий в **Cloudflare Dashboard → Workers & Pages → Create → Pages** (Build command: пусто, Build output directory: `web`). Либо задеплойте через CLI:
   ```bash
   npx wrangler pages deploy web
   ```
2. В **Settings → Environment variables (Production, Secrets)** задайте:
   - `PANEL_PASSWORD_HASH`
   - `SESSION_SIGNING_KEY`
   - `LAMBDA_URL` (Function URL из шага 6)
   - `LAMBDA_SECRET`
   - `AWS_AGENT_URL` (`https://<ваш-поддомен>.duckdns.org`)
   - `AGENT_SHARED_SECRET`
   - `PUBLIC_SERVER_HOST` (`<ваш-поддомен>.duckdns.org`)
   - `JAVA_PORT` (`25565`)
   - `BEDROCK_PORT` (`19132`)
   - *(опционально)* `SEED_MAP_URL` — если хотите кнопку внешней карты
   - *(рекомендуется)* привяжите бесплатный KV namespace под именем `AUTH_KV` для распределённого rate-limit между дата-центрами Cloudflare.

После первого деплоя откройте ваш `https://<project>.pages.dev`, введите пароль — панель покажет статус EC2 и позволит будить/усыплять сервер, следить за RAM/Swap/диском/TPS, управлять Java- и Bedrock-игроками, загружать плагины `.jar` и читать журнал `latest.log`.
