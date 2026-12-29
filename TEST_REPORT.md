# Raport kontroli kodu — 29.12.2026

## Kontrole wykonane w dostępnym środowisku

| Kontrola | Wynik | Zakres |
|---|---|---|
| Składnia JavaScript (`node --check`) | PASS | Kontrola składni skryptu; dodatkowo sprawdzono brak odwołań do usuniętych kontrolek. |
| XML manifestu i layoutu | PASS | Manifest, layout i styles.xml poprawnie parsują się w parserze XML. |
| Kompilacja Kotlin/Android | NOT RUN | W tym środowisku nie ma Android SDK ani Gradle. |
| Instalacja i test na telefonie | NOT RUN | Brak podłączonego urządzenia/emulatora. |
| Test dokładności ALPR na filmach | NOT RUN | Modele detekcji są dołączane podczas CI; brak zestawu oznaczonych nagrań i pomiarów skuteczności. |

## Zmiany w tym etapie

- Lokalny przycisk skanowania uruchamia WorkManager, a nie pętlę Gemini przewijającą widoczny odtwarzacz.
- Gemini pozostaje ręczną analizą pojedynczej klatki; usunięto automatyczne okresowe wywołania Gemini z podglądu RTSP.
- OCR offline analizuje osobne linie tekstu, filtruje ich proporcje obrazu i łączy powtarzające się kandydaty.
- Dodano listę kandydatów z liczbą obserwacji i ostatnim czasem.
- Zmieniono wybór pliku na Android Storage Access Framework z uprawnieniem persistable.
- Błędy odczytu źródła kończą zadanie błędem zamiast tworzyć automatyczną pętlę ponowień.

## Znane ograniczenia i następne bramki jakości

1. Dodać i przypiąć wersję licencjonowanego modelu detekcji pojazdów/tablic działającego na Androidzie.
2. Dodać OCR tablic (nie ogólny OCR tekstu), korektę znaków i ocenę jakości.
3. Dodać klasyfikatory marki/modelu/koloru/typu nadwozia, jeśli będą dostępne odpowiednie modele i dane.
4. Zbudować APK w GitHub Actions i naprawić ewentualne błędy kompilacji.
5. Wykonać testy instalacji, pracy w tle, wznowienia, RTSP i dokładności na oznaczonych filmach.

Nie deklarujemy, że aplikacja jest gotowa do użytku produkcyjnego ani że jej skuteczność została zmierzona.


## YOLOv11 integration update (2026-12-29)

- Added ONNX Runtime Android dependency and `YoloPlateDetector` inference adapter.
- Added GitHub Actions model download step for the single-class YOLOv11n plate detector.
- Offline worker now OCRs detected plate crops first and keeps full-frame OCR only as a fallback.
- Added detector confidence and engine provenance to candidate records.
- Not yet verified by an Android build or device inference in this environment (Android SDK/Gradle toolchain is unavailable here).
- Model repository reports validation metrics only and explicitly says no separate test set was used; do not treat those metrics as Polish CCTV accuracy.


## Integracja detekcji pojazdów (2026-12-29)

- Dodano `YoloVehicleDetector.kt` z modelem YOLOv8n ONNX (wejście 640×480, wyjście COCO 84×6300) i filtrowaniem klas: samochód, motocykl, autobus, ciężarówka.
- Worker uruchamia detektor pojazdów i tablic na tej samej klatce, łączy tablicę z pojazdem po położeniu i zapisuje kategorię, confidence oraz bounding box.
- Dodano pobieranie modelu pojazdów w GitHub Actions.
- Marka, model i kolor pozostają jawnie `NIEUSTALONE`; obecny model COCO nie potrafi ich wiarygodnie klasyfikować.
- Nadal NOT RUN: kompilacja Android, inferencja na telefonie, testy wydajności i dokładności. URL i kształt modelu trzeba potwierdzić w pierwszym buildzie/inferencji CI; brak dostępu do Android SDK/Gradle w tym środowisku.
