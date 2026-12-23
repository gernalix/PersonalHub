# Copenhagen street addresses

The editor searches a bundled street address index before network providers.
A suggestion supplies an address and coordinates for a draft. Only an explicit
save creates a place. Geofences use the active saved places in the current
profile. People continues to search saved places.

## Source and reuse

| File or input | Coverage and transformation | Credit |
| --- | --- | --- |
| `copenhagen.tsv.gzip` | 84,060 current address entrances on 2,649 streets in Copenhagen municipality, grouped by street and postal district on 14 December 2026. Each entry has a house number, optional suffix and WGS84 coordinates. | [Danmarks Adresseregister (DAR), DMI Kort og Grunddata](https://danmarksadresser.dk/om-adresser/danmarks-adresseregister-dar), via [Københavns Kommune WFS](https://wfs-kbhkort.kk.dk/k101/ows?service=WFS&version=2.0.0&request=GetCapabilities). [Terms](https://dataforsyningen.dk/terms) and [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). |

Extract `assets/addresses/copenhagen.tsv.gzip` from the APK and decompress
the UTF-8 tab-separated data. Keep the credits and license links with the file.
The Android geocoder can contact a network service for unmatched queries.
The optional Google Places lookup is off by default. Routes and reverse
geocoding have independent settings.

## Updating the bundled street index

Builds and ordinary tests never fetch a feed. When preparing a new edition,
verify the terms and keep the original public inputs outside the checkout.

1. Query the municipal WFS endpoint `https://wfs-kbhkort.kk.dk/k101/ows` with
   `service=WFS`, `version=2.0.0`, `request=GetFeature`,
   `typeNames=k101:dar_adgangsadresser` and `cql_filter=status='Gældende'`.
   Use `resultType=hits` to obtain `numberMatched`. For the data requests replace
   `resultType` with `outputFormat=csv`, `sortBy=objectid A`, `count=20000`,
   `startIndex` equal to the number of rows already read, and
   `propertyName=vejnavn,husnummer,husbogstav,postnummer,postdistrikt,longitude,latitude`.
   Save pages as `public-dar-0.csv`, `public-dar-20000.csv` and so on.
2. Set `PH_DAR_SOURCES` to the directory and run
   `python3 -B core/location/tools/pack_copenhagen_addresses.py --count "$numberMatched" --output "$PH_DAR_SOURCES/copenhagen.tsv.gzip" "$PH_DAR_SOURCES"/public-dar-*.csv`.
   Compare with the bundled entrances or replace them when intentionally updating.
3. The optional `CopenhagenSnapshotTest` compares all the source entrances
   with the bundled index when `PH_DAR_SOURCES` is provided to a hosted job.

The bundled edition has SHA-256
`e8b43d2727b29f489e5fa626d9abcc45ababec2b9234bb317f7ff83ac3ef40c8`.
