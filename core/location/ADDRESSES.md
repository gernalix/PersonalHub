# Copenhagen offline search and place recognition

Places → Public searches local names, addresses, categories and proposed tags. The
place editor and Explore resolve local results without a key. OsmAnd still displays
the map and temporary markers. The offline index has no map tiles or routing graph.
People continues to search saved places.

## Sources and reuse

| File or input | Coverage and transformation | Credit |
| --- | --- | --- |
| `copenhagen.tsv.gzip` | 84,060 current address entrances on 2,649 streets in Copenhagen municipality, grouped by street and postal district on 14 December 2026. Each entry has a house number, optional suffix and WGS84 coordinates. | [Danmarks Adresseregister (DAR), DMI Kort og Grunddata](https://danmarksadresser.dk/om-adresser/danmarks-adresseregister-dar), via [Københavns Kommune WFS](https://wfs-kbhkort.kk.dk/k101/ows?service=WFS&version=2.0.0&request=GetCapabilities). [Terms](https://dataforsyningen.dk/terms) and [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). |
| `greater-copenhagen.tsv.gzip` | 29,178 points, closed ways and multipolygons from the [BBBike Copenhagen extract](https://download.bbbike.org/osm/bbbike/Copenhagen/Copenhagen.osm.gz) dated 13 December 2026. Filtered and transformed for search and recognition. | [© OpenStreetMap contributors](https://www.openstreetmap.org/copyright). The derived public places database is available under the [Open Database License 1.0](https://opendatacommons.org/licenses/odbl/1-0/). |
| Business address enrichment | [Food business export](https://pub.fvst.dk/publikationer/Smileydata.xml), 14 December 2026. Where the OSM food authority reference and the business name agree, use the registered street and postal district. | [Fødevarestyrelsen, source and reuse terms](https://www.findsmiley.dk/om-smiley/statistik-og-data/hent-smileydata). Only identification and address fields are read. No ratings, inspection records or logos are included. |

These files travel in the APK under `assets/addresses/`. To obtain the machine-readable
databases, extract the two entries from the APK as ZIP members, then decompress their
gzip payloads. They are UTF-8 tab-separated files. The final extension avoids Android's
special handling of `.gz` assets. Keep the credits, license links and access to the
derived database in any redistribution. The personal database stays separate.

### Coverage and precision

The greater Copenhagen extract uses 55.55–55.95° N and 12.15–12.77° E. Public source data
can be incomplete or stale. The selection includes named points of interest and useful
unnamed facilities such as playgrounds, toilets and drinking water. It omits explicitly
private, disused or closed entries and most street fixtures. A public data entry does
not guarantee that a site is accessible or open right now.

Each place row contains the OSM type prefix and numeric ID, name, category, subtype,
branch, formatted address, latitude, longitude, optional attributes as JSON, first
missing edition, measured extent in metres and an optional outline. The attribute
allowlist in `CopenhagenPublicData.kt` includes names, brand, operator, opening hours,
website, phone, accessibility, fee, sport, cuisine, dietary options and external
identifiers. Missing values stay absent. The label or business name alone cannot
establish a branch's coordinates.

The initial snapshot has 6,418 measured extents. The center is computed inside a
mapped area where the geometry permits. The catalog retains 2,559 larger, closed
outlines. Offsets are east,north metres, with semicolons between vertices and
slashes between paths. The crossing test includes holes. `PlaceRadius` uses the
farthest vertex plus a small margin, with per-type bounds. Without an outline a
type estimate is used. A shop may use 20 m and a park 180 m. Fælledparken uses
677 m. A matching outline refines the circle check using the reported uncertainty.
An explicit personal radius takes precedence.

### Network and profile boundaries

- Catalog updates are off by default. In **Settings → Optional services**, enable
  **Automatically update the offline catalog** to schedule both tasks. WorkManager
  requires charging, unmetered connectivity and enough storage. It checks places
  every seven days and entrances every 30 days. Actual start times depend on Android.
- The 13 December city gzip was 106.0 MB and the food XML 59.9 MB. If the city edition
  is unchanged, the client skips parsing it and fetching the food registry. A new
  edition costs about 166 MB before any additional HTTP compression. The address
  export is about 9.6 MB. Only the selected rows are retained, about 2.23 MB
  compressed for this edition. The city importer streams XML and uses temporary
  file-backed indexes. It checks for at least 260 MB free before import.
- The update requests use fixed public URLs. They contain no search string,
  position, credentials, profile ID or saved-place information. Checks cover size,
  schema, coordinates, source counts, prior coverage and duplicate entries. A
  corrupt or interrupted download leaves the previous edition usable. Disabling
  updates withdraws the current token, cancels both tasks and keeps local files.
- An entry absent from one complete, newer city edition is flagged and excluded
  from automatic arrivals. A second distinct absence retires only the public copy.
  Saved places, explicit choices and visit history survive. Automatic assignments
  and radius decisions belong to the active profile. No shared private database
  is built from the public files.
- Android's geocoder can contact a network service for unmatched queries. Google
  Places for unmatched searches has a separate, default-off setting. A saved
  public venue already has local metadata. Existing optional services such as
  route lookup and coordinate-based metadata lookup have separate data flows.

## Rebuilding a snapshot on Fedora

Builds and ordinary tests do not fetch public feeds. Keep the full inputs outside
the checkout. Use a fresh directory for each edition and compare the public terms
and source identity before replacing bundled files.

1. Save the two linked downloads as `Copenhagen.osm.gz` and `Food.xml`. Record the
   city's HTTP Last-Modified date. Do not use the day of a retry as a new edition.
2. Query the municipal WFS endpoint `https://wfs-kbhkort.kk.dk/k101/ows` with
   `service=WFS`, `version=2.0.0`, `request=GetFeature`,
   `typeNames=k101:dar_adgangsadresser` and `cql_filter=status='Gældende'`.
   Use `resultType=hits` to obtain `numberMatched`. For the data requests replace
   `resultType` with `outputFormat=csv`, `sortBy=objectid A`, `count=20000`,
   `startIndex` equal to the number of rows already read, and
   `propertyName=vejnavn,husnummer,husbogstav,postnummer,postdistrikt,longitude,latitude`.
   Save pages as `public-dar-0.csv`, `public-dar-20000.csv` and so on.
3. Set `PH_PUBLIC_CATALOG_SOURCES` to the directory and run
   `python3 -B core/location/tools/pack_copenhagen_addresses.py --count "$numberMatched" --output "$PH_PUBLIC_CATALOG_SOURCES/copenhagen.tsv.gzip" "$PH_PUBLIC_CATALOG_SOURCES"/public-dar-*.csv`.
   Compare with the bundled entrances or replace them when intentionally updating.
4. Through the local Android test history wrapper, run
   `:core:location:testDebugUnitTest --rerun --tests com.gernalix.personalhub.core.location.CopenhagenSnapshotTest`.
   It checks the DAR output and uses the same streaming city importer as Android.
   The generated file is `$PH_PUBLIC_CATALOG_SOURCES/imported-places.tsv.gzip`.
   Review totals, removals, counts by type, reference points and perimeters before
   updating the two assets and their edition times in `PlaceCatalogFiles.kt`.
5. Run the location and Places tests, including `PlaceAutoTagsTest` and
   `PublicGeofenceTest`. For the optional Android runtime check, stage the same
   public inputs under the isolated emulator QA package's `files/qa-city-inputs/`.
   Use the connected test gate for `CopenhagenCatalogDeviceTest` with
   `-e citySnapshots true`. It reads local files without publishing an update.
   For an explicitly connected test on an empty, charging and unmetered QA guest,
   select `CopenhagenFeedDeviceTest` with `-e refreshPublicCatalog true`. This
   separately exercises the real worker, public HTTPS endpoints and atomic install.
   It revokes the test grant and removes the new QA files on exit.

### SHA-256 for the bundled edition

```text
fca25f2865b339a9ff1e14a6bae11b693e6a47b8e54344fa29c34044bc5d2ec0  Copenhagen.osm.gz
02d1dc548e26c251a1beaf222b76f7d5763488917f79c68cba144b53de8cbca4  Food.xml
e8b43d2727b29f489e5fa626d9abcc45ababec2b9234bb317f7ff83ac3ef40c8  copenhagen.tsv.gzip
474849272bab78f75452a5817c92c9b7ca01669ea28c27438e22311211cde3c8  greater-copenhagen.tsv.gzip
```
