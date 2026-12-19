# Fotopułapka

Aplikacja Android do łapania myszy na nagraniu: telefon stoi w kuchni, po uzbrojeniu nagrywa
non stop do krótkich segmentów w cache i kasuje to, w czym nic się nie dzieje. Gdy wykryje ruch,
skleja do jednego klipu: **10–20 s przed ruchem + cały ruch + 60 s po ostatnim ruchu**
(z dźwiękiem) i zapisuje do `Filmy/Fotopulapka` w Galerii. Godzina w nazwie pliku to moment ruchu.

## Użycie
1. Zainstaluj `Fotopulapka.apk` z zakładki Releases, nadaj uprawnienia (kamera, mikrofon, powiadomienia).
2. Podłącz telefon do ładowarki i ustaw go tak, by kadr obejmował podłogę/szafkę przy ścianie.
3. Dotknij **Bateria: pozwól w tle** i zezwól (ważne na Xiaomi/Samsung/Huawei).
4. **Uzbrój** – masz 15 s na wyjście z kadru. Po 20 s bez dotyku ekran ściemnia się na czerń.
5. Działa całą noc: usługa pierwszoplanowa + wake lock, więc nagrywa nawet po zgaszeniu ekranu.
   Rano lista klipów jest w aplikacji.
   Nagrywanie ciągłe grzeje telefon i zjada baterię – zostaw go na ładowarce, najlepiej w przewiewnym miejscu.

Orientacja: **Auto** (wg położenia telefonu), **Pionowo** albo **Poziomo** – ekran aplikacji obraca się razem z wyborem, a nagrania zapisują się w tej orientacji.

Wskazówki: bez światła telefon widzi słabo – zostaw zapalone światło pod szafką/nocną lampkę
albo włącz „Latarkę podczas nagrywania". Czułość reguluj suwakiem, podgląd „ruch: N" pomaga ją ustawić.

## Podgląd na żywo
Telefon wysyła zdarzenia (ruch, zapisany klip, „czuwam" co 2 min + bateria) na kanał ntfy.sh,
a strona z folderu `web/` (Vercel) pokazuje w czasie rzeczywistym, czy pułapka została wywołana.
Kanał można też zasubskrybować w aplikacji ntfy, żeby dostawać push na telefon.
