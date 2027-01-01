# TrailBridge 0.5.2 -- Release Notes

*[English version below.](#trailbridge-052----release-notes-english)*

Gegenüber 0.5.1. Vorabversion: `v0.5.2-rc1`.

## Neu

- **Verlauf der Route auf dem BikeComputer.** TrailBridge schickt die nächsten 200 m der Route als Linie
  mit, der BikeComputer zeichnet sie, mit den Abbiegepfeilen an ihrer Stelle auf der Linie. So ist zu
  sehen, was keine Anweisung sagt: eine sanfte Kurve, an der ein Weg "geradeaus" abzweigt, oder ein
  neuer Weg, der in der Karte noch fehlt. Abseits der Route zeigt die Linie, wo die Route liegt.
  Braucht die passende Firmware; ältere Firmware zeigt alles wie bisher.
  - Navigiert OsmAnd, erscheint die Linie nur, solange es der in TrailBridge geladenen Route folgt (beide
    sind sich über die Reststrecke einig). Ein Ziel, das nur in OsmAnd gewählt ist, hat keine Linie: Seinen
    Verlauf gibt OsmAnd nicht heraus.
- **"Abseits der Route" kommt früher:** ab 25 m statt erst ab 50 m, wenn der Abstand wächst. Auf einer
  aufgezeichneten Fahrt sind das 5 bis 11 s. Auf einem Weg, der neben der Route verläuft, bleiben die
  Abbiegehinweise; bei ungenauem GPS liegt die Grenze höher.

## Stand der Tests

Mit Unit-Tests und mit aufgezeichneten Fahrten nachgespielt, von der App bis zum Parser der Firmware.
Eine echte Fahrt steht noch aus.

---

# TrailBridge 0.5.2 -- Release Notes (English)

Changes since 0.5.1. Pre-release: `v0.5.2-rc1`.

## New

- **The course of the route on the BikeComputer.** TrailBridge sends the next 200 m of the route as a line,
  and the BikeComputer draws it, with the turn arrows at their place on the line. It shows what no
  instruction says: a gentle bend where a path branches off "straight on", or a new track that is
  still missing on the map. Off the route the line shows where the route is. Needs the matching
  firmware; older firmware shows everything as before.
  - While OsmAnd navigates, the line only appears as long as it follows the route loaded in TrailBridge (the
    two agree on the distance left). A destination chosen in OsmAnd alone has no line: OsmAnd does not
    hand out its course.
- **"Off route" comes earlier:** from 25 m instead of 50 m if the distance is growing. On a recorded ride
  that is 5 to 11 s. On a path running beside the route the turn hints stay; with a poor GPS fix the
  limit is higher.

## What has been tested

With unit tests and by replaying recorded rides, from the app to the firmware's parser. A real ride is
still to come.
