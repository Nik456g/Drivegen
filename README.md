# Drivegen — эмулятор Sega Mega Drive для Android

This student project is a Kotlin Android Sega Mega Drive emulator.

This update removes background playback. When the app loses foreground (including device screen lock), the emulator pauses, waits for the current frame loop to stop, and writes an automatic machine + scheduler snapshot. When the app regains window focus, it resumes only if it was playing before the lock. A manually paused game remains paused.

Virtual controls are larger; START is placed separately near the lower center, slightly toward A/B/C.

See `RELEASE_NOTES.txt` and `BUILD_STATUS.txt` for exact scope and validation limits.


### Локальная Wi-Fi игра
Откройте раздел «Локальная сеть» на обоих телефонах. Подключите их к одной Wi-Fi сети (или подключите второй телефон к точке доступа первого). На первом устройстве нажмите «Создать комнату». Второй телефон автоматически обнаружит комнату в списке — останется выбрать её. Ручной ввод IP больше не требуется. Проверка идентичности ROM и обмен вводом по UDP сохранены.


### Диагностика отсутствующего звука колец Sonic 3

В этой версии добавлены снимок операторов FM5, RMS/peak вклада FM-каналов в последний PCM-блок, раздельные KEY-ON/KEY-OFF, история указателя SFX-дорожек и счётчики Z80-прерываний. Это диагностические изменения, а не готовое исправление звука. Генерация звуковых отсчётов не менялась; на синтетическом тесте выход PCM до и после добавления диагностики совпал побитно.

Проверяемый образ Sonic 3 USA имеет CRC32 `9BC192CE` и SHA-1 `75E9C4705259D84112B3E697A6C00A0813D47D71`. ROM не включён в архив.

## Автор проекта

**Бурдин Никита Михайлович** — автор проекта Drivegen.

В приложении сведения об авторе доступны в разделе «Настройки» в блоке «Об авторе».


Название приложения и проекта — **Drivegen**. Технический идентификатор Android-пакета `ru.megadrive.kotlin` сохранён для совместимости обновлений.
