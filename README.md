# ALPR Vision AI — projekt Android

Natywna aplikacja Android (Kotlin + WebView) z odtwarzaniem RTSP, lokalnym OCR nagrań w tle oraz opcjonalną ręczną weryfikacją pojedynczej klatki przez Gemini.

## Co jest zaimplementowane w tym etapie

- Odtwarzanie lokalnego wideo w interfejsie aplikacji.
- Odrębny worker Android WorkManager analizujący wybrane nagranie; skanowanie nie przestawia widocznego odtwarzacza.
- Praca workera jako zadania pierwszoplanowego z powiadomieniem, zapisem czasu postępu i możliwością wznowienia po ponownym uruchomieniu analizy.
- Lokalny OCR ML Kit (język łaciński), filtrowanie linii po proporcjach obrazu i formacie przypominającym polską tablicę.
- Dwa niezależne modele ONNX: YOLOv11n wykrywa tablice, a YOLOv8n (COCO) wykrywa samochody, motocykle, autobusy i ciężarówki.
- Łączenie prostokąta tablicy z pojazdem, którego obszar zawiera środek tablicy (z awaryjnym dopasowaniem po przecięciu prostokątów). Typ pojazdu i pewność detekcji są zapisywane razem z odczytem tablicy.
- Łączenie powtarzających się odczytów w kandydata z licznikiem obserwacji.
- RTSP przez Media3/ExoPlayer; klatka z kamery może być przekazana do ręcznej analizy Gemini.
- Gemini nie jest uruchamiany automatycznie podczas lokalnego skanowania. Użytkownik sam wybiera ręczną analizę klatki.
- Eksport CSV dla rekordów dodanych przez interfejs analizy Gemini.
- Wybór pliku przez Android Storage Access Framework z próbą zachowania uprawnienia do odczytu URI.

## Uczciwe ograniczenia — to jeszcze nie jest gotowy silnik ALPR

Moduł offline ma detektor tablic YOLOv11n oraz detektor kategorii pojazdów YOLOv8n COCO. ML Kit nadal rozpoznaje ogólny tekst na wycinku tablicy, a filtr i wzorzec polskich tablic wyłapują kandydatów. Mogą występować pominięcia i fałszywe trafienia. Kandydat nie jest potwierdzonym numerem rejestracyjnym.

Offline nie ma jeszcze klasyfikacji marki, modelu, koloru, typu nadwozia ani cech pojazdu. Nie ma też wiarygodnego śledzenia tego samego pojazdu między kamerami. Te funkcje wymagają dodania modeli wizyjnych i sprawdzenia ich na oznaczonych nagraniach.

Praca w tle zależy od ograniczeń Androida, producenta telefonu, oszczędzania baterii i limitów usług pierwszoplanowych. Nie można obiecać nieprzerwanej pracy bez ograniczeń na każdym telefonie.

## Budowanie APK

Repozytorium zawiera workflow GitHub Actions `.github/workflows/android-apk.yml`. Po wysłaniu projektu na GitHub:

1. Otwórz repozytorium i zakładkę **Actions**.
2. Wybierz **Build ALPR Vision AI APK**.
3. Kliknij **Run workflow**.
4. Po zakończeniu otwórz wykonane zadanie i pobierz artefakt `ALPR-Vision-AI-debug-apk`.

Można też budować lokalnie w Android Studio z JDK 17 i Android SDK 36 poleceniem `gradle assembleDebug`.

## Walidacja

W tym środowisku nie ma Android SDK ani Gradle, więc nie deklarujemy udanej kompilacji APK ani testu na telefonie. Przed uznaniem aplikacji za gotową trzeba przeprowadzić kompilację CI, test instalacji na urządzeniu oraz testy na oznaczonych nagraniach (dokładność pełnego numeru, błąd znaków, fałszywe trafienia, pominięcia, szybkość, temperatury i zużycie baterii).

Zbiór do rozpoczęcia testów: AGH Parking Database — https://qoe.agh.edu.pl/parking-database/.


## Lokalna detekcja tablic YOLOv11 (ONNX)

Projekt ma teraz dwustopniowy tor analizy: **YOLOv11 wykrywa prostokąty tablic**, a ML Kit OCR odczytuje znaki wyłącznie z wykrytych wycinków. Gdy model nie zostanie załadowany, aplikacja zachowuje tryb awaryjny OCR całej klatki. Gemini nie jest wymagane.

Model `license-plate-finetune-v1n.onnx` jest pobierany podczas budowania APK przez GitHub Actions z repozytorium MorseTech Lab (Hugging Face). Nie jest dołączony do archiwum źródłowego, aby nie pakować niezweryfikowanego binarium. Źródło podaje, że model wykrywa wyłącznie obszar tablicy — nie odczytuje znaków — i należy go łączyć z OCR. Podane przez autora metryki pochodzą ze zbioru walidacyjnego bez osobnego test setu, więc nie są gwarancją skuteczności na polskim monitoringu.

**Licencja modelu:** repozytorium modelu deklaruje AGPL-3.0. Ultralytics wskazuje, że użycie ich kodu/architektury/wytrenowanych modeli wymaga AGPL-3.0 dla całego projektu albo licencji Enterprise. Ten projekt jest przeznaczony do publicznego rozwijania jako open source; przed użyciem komercyjnym lub zamkniętą dystrybucją trzeba uzyskać opinię prawną i sprawdzić warunki licencji.

Dokumentacja: [model MorseTech Lab](https://huggingface.co/morsetechlab/yolov11-license-plate-detection), [licencja Ultralytics](https://www.ultralytics.com/license).

### Ważne ograniczenia i następne testy

- Model jest detektorem tablic, a nie modelem rozpoznawania marki/modelu/koloru pojazdu.
- OCR nadal generuje kandydatów do weryfikacji; wynik nie jest potwierdzeniem tożsamości pojazdu.
- Do oceny jakości potrzebny jest zestaw polskich nagrań z ręcznie opisanymi tablicami oraz pomiar precision/recall i dokładności całego odczytu.
- GitHub Actions pobiera model przy budowaniu APK; po instalacji detekcja działa lokalnie i nie wymaga internetu.


## Połączenie detekcji tablic i pojazdów

Podczas analizy każdej klatki aplikacja uruchamia lokalnie dwa modele: YOLOv11n do lokalizacji tablic oraz YOLOv8n wytrenowany na COCO do lokalizacji pojazdów. Tablica jest przypisywana do wykrytego pojazdu na podstawie położenia jej środka w prostokącie pojazdu (w razie potrzeby wybierany jest pojazd z największym przecięciem). Następnie ML Kit OCR odczytuje tekst z wycinka tablicy. W rekordzie zapisywane są: numer-kandydat, typ pojazdu, pewność obu detekcji i współrzędne pojazdu.

**Granica możliwości:** model COCO rozpoznaje ogólną kategorię (samochód, motocykl, autobus, ciężarówka), ale nie markę, model ani kolor. Te pola są jawnie oznaczane jako nieustalone — nie są zgadywane. Do wiarygodnej identyfikacji marki/modelu/koloru potrzebne są kolejne, wyspecjalizowane modele i testy na nagraniach podobnych do docelowego monitoringu. Model YOLOv8n jest modelem pochodnym Ultralytics i jego karta wskazuje licencję AGPL-3.0; przed dystrybucją należy sprawdzić zgodność całego projektu z warunkami tej licencji.
