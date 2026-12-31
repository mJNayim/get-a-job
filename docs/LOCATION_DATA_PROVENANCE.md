# Bangladesh Location Dataset Provenance

- **Asset Path:** `app/src/main/assets/bd_locations.json`
- **Loader:** `app/src/main/java/com/getajob/tracker/domain/BangladeshLocations.kt`
- **Dataset Scope:** Offline cascading `Division -> District -> Upazila/Thana` selector for `My Profile` addresses.

## Structure

- Format & encoding: JSON object, pure ASCII (English labels only)
- Counts: `8` Divisions · `64` unique Districts · `510` Upazila/Thana entries · `0` empty · `0` intra-district duplicates
- Custom fallback: Users can enter custom Upazila/Thana names in `My Profile` for unlisted metropolitan thanas.

## Notes

- This file contains factual public administrative names only (no third-party code or library bundled).
- Bengali labels (`bn`) are not included.
- Statutory completeness against the latest official Bangladesh Bureau of Statistics (BBS) / `bangladesh.gov.bd` release and metropolitan thana rosters has not been formally cross-checked.
