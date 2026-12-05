# Minecraft Server и веб-панель

Приватный репозиторий с исходным кодом BlockPanel, Fabric-моста, веб-интерфейсом и тестами.

## Что находится в Git

- `BlockPanel/src` — исходники Paper-плагина и PanelHost.
- `BlockPanel/FabricBridge/src` — исходники Fabric-моста.
- `BlockPanel/tests` — интеграционные тесты панели и серверных сценариев.
- `panel-ui` — файлы веб-интерфейса.

## Что сюда не загружается

Миры, резервные копии, серверные JAR-файлы и библиотеки, Java Runtime, журналы,
пароли, токены Playit, список операторов и индивидуальные конфиги исключены через
`.gitignore`. Не добавляйте их принудительно через `git add -f`.

Git хранит исходники и историю изменений, но не является резервной копией миров.
Сохраняйте папки миров отдельно и делайте копии после штатной остановки сервера.

## Отправить обновление

После изменения исходников и проверки:

```powershell
git add README.md .gitignore BlockPanel/src BlockPanel/FabricBridge/src BlockPanel/FabricBridge/build.gradle BlockPanel/FabricBridge/settings.gradle BlockPanel/FabricBridge/gradle.properties BlockPanel/tests panel-ui
git commit -m "Опишите изменение"
git push
```

На другом компьютере исходники можно получить командой `git pull` из папки
репозитория. Это обновит исходники, но само по себе не заменит работающие JAR-файлы
сервера. Перед установкой соберите нужные компоненты и остановите игровой сервер
штатно. Миры при обычном `git pull` остаются за пределами репозитория.

## Интеграционные тесты панели

Тесты требуют отдельный тестовый экземпляр PanelHost и копию сервера. Не запускайте
их против рабочего сервера: сценарий жизненного цикла запускает и останавливает
Fabric и Paper.

```powershell
$env:BLOCKPANEL_TEST_URL = 'http://127.0.0.1:18765'
$env:BLOCKPANEL_TEST_ROOT = 'ПУТЬ_К_ИЗОЛИРОВАННОЙ_КОПИИ_СЕРВЕРА'
Invoke-Pester -Script .\BlockPanel\tests\PanelHost.Integration.Tests.ps1
Invoke-Pester -Script .\BlockPanel\tests\ServerLifecycle.Integration.Tests.ps1
```
