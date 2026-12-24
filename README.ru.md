# Lumen OS Live

Приложение для проекторов XGIMI, которое ставит [Lumen OS](https://github.com/Project-Lumen-OS/lumen-os) по сети, без
компьютера и без кабеля USB. Оно узнаёт модель проектора и ищет её в подписанном списке сборок Lumen OS. Если сборка для этой модели
опубликована, приложение её предлагает: стабильную версию или самую новую бету, если выбрать «Бета». Перед использованием каждый файл проверяется по подписи прямо на
проекторе. Сначала Lumen OS можно попробовать в Lumen OS Live: система XGIMI и ваши файлы остаются как есть.

Lumen OS всегда скачивается через интернет самого проектора, по Wi-Fi или Ethernet. Это приложение и есть единственный
способ её поставить. Исключение одно, XGIMI Play 6: он пока ставится с компьютера, см. его
[инструкцию](https://github.com/Project-Lumen-OS/lumen-os/blob/main/docs/install/computer-install/ru.md).

[English version](README.md)

## Какие проекторы подходят

<!-- models:installer:begin -->
| Проектор | Код модели | Что предлагает Lumen OS Live |
|---|---|---|
| XGIMI Z9X | G0082 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI Z9X Flagship | G0118 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI Z9X HB | G0130, G0148 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 | G0087 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Plus | G0063 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Plus Highlight | G0079 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Plus New | G0086 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Pro | G0088 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Pro Master | G0077 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Pro Max Highlight | G0089 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Ultra | G0067 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI RS 20 Ultra Master | G0078 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI T10 | G0070 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI TITAN Noir | H0061 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI TITAN Noir Max | H0063 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI TITAN Noir Pro | H0062 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI X50 Ultra | G0111 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI X50 Ultra Max | G0100 | Lumen OS Live, Установить Lumen OS насовсем |
| XGIMI Play 6 | G0058 | С компьютера, не через Lumen OS Live |
| XGIMI AURA 3 Max | G0104 | только Lumen OS Live |
| XGIMI MIRA 4K | G0109 | только Lumen OS Live |
| XGIMI MIRA 4K Pro | G0110 | только Lumen OS Live |
| XGIMI RS30 Pro | G0125 | только Lumen OS Live |
| XGIMI RS30 Pro Flagship | G0171 | только Lumen OS Live |
| XGIMI RS30 Pro Max | G0124 | только Lumen OS Live |
| XGIMI RS30 Ultra | G0114 | только Lumen OS Live |
| XGIMI RS30 Ultra Flagship | G0169 | только Lumen OS Live |
| XGIMI RS30 Ultra Highlight | G0170 | только Lumen OS Live |
| XGIMI RS30 Ultra Max | G0115 | только Lumen OS Live |
| XGIMI RS30 Ultra Max Flagship | G0155 | только Lumen OS Live |
<!-- models:end -->

## Как поставить приложение

1. Скачайте из [последнего релиза](https://github.com/Project-Lumen-OS/lumen-installer/releases/latest) файл Lumen OS Live с окончанием `.apk1`
   и скопируйте его на флешку (FAT32 или exFAT). Флешка нужна только для приложения.
2. Вставьте флешку в проектор, откройте файл в файловом менеджере XGIMI и подтвердите установку.
3. Подключите проектор к интернету, откройте Lumen OS Live и следуйте подсказкам на экране.

Приложение ставится поверх любой прежней версии Lumen OS Live. Каким проекторам и версиям прошивки доступна Lumen
OS, решает подписанный список сборок в [выпуске index](https://github.com/Project-Lumen-OS/lumen-installer/releases/tag/index),
собранный из опубликованных [выпусков Lumen OS](https://github.com/Project-Lumen-OS/lumen-os/releases), а не приложение.
Когда выходит сборка для нового проектора, то же приложение её предлагает. Проектор без сборки приложение не трогает.

## Новая Lumen OS Live

Когда выходит новая сборка, кнопка «Подготовить новую Lumen OS Live» ставит её вместо установленной, и ваши
приложения и настройки в Lumen OS Live остаются. Если в этот раз их сохранить нельзя, приложение заранее скажет
почему и удалит старую Lumen OS Live только после вашего согласия. Если экран обновлений внутри Lumen OS Live
предлагает «Перезапустить и переустановить», проектор перезапустится, и это приложение сразу подготовит новую сборку.

## Для разработчиков

В этом репозитории есть всё, из чего состоит приложение. Как оно устроено: [docs/DESIGN.md](docs/DESIGN.md) (на английском).

Нужны Linux, JDK 21 и Android SDK с платформой 34 и build tools 36.0.0. В Ubuntu:

```sh
sudo apt install openjdk-21-jdk-headless python3 openssl curl zip unzip perl erofs-utils mksh
export ANDROID_HOME=$HOME/android-sdk        # внутри cmdline-tools/latest
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;36.0.0"
```

```sh
./gradlew assemble    # приложение без подписи: build/LumenInstaller-unsigned.apk
./gradlew check       # тесты на этом компьютере, проектор не нужен
./gradlew mutants     # нарочно портит код и проверяет, заметят ли это тесты, для изменений в движке
```

Как собрать приложение со своим ключом, где что лежит и какие файлы взяты из lumen-os, написано в [английской версии](README.md#for-developers).

## Лицензия

<!-- licence:begin -->
Lumen Installer создал Kamal Muradov. Собственный код проекта распространяется по лицензии [PolyForm Noncommercial License 1.0.0](LICENSE).
Простыми словами:

- Можно бесплатно пользоваться дома, для учёбы, как хобби и в некоммерческих организациях, например в школах
  и благотворительных фондах.
- Можно читать исходный код и изучать, как всё устроено.
- Можно делиться официальными сборками без изменений, вместе с лицензией и файлом [NOTICE](NOTICE).
- Нельзя использовать в коммерческих целях: продавать, брать деньги за установку, использовать в работе
  компании, делать на основе проекта платные дополнения или услуги.

Лицензия действует для всего репозитория, в том числе для прежних версий. Копии, полученные по лицензии
Apache 2.0 до 26 ноября 2026, сохраняют права, которые дала та лицензия.

Части, которые написали другие люди, остаются под своими лицензиями (Apache 2.0 у значков Material Symbols): [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Название и логотип:
[TRADEMARKS.md](TRADEMARKS.md).

Это короткий пересказ. Решает текст лицензии в [LICENSE](LICENSE).
<!-- licence:end -->
