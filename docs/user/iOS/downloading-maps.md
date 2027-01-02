# Downloading Maps

The **Regions** tab lets you browse the map, select an area, and download tiles for offline use.

## Browsing the Map

The interactive map supports three tile styles — switch between them using the segmented control at the top:

| Style | Icon | Best For |
|-------|------|----------|
| **Roads** | Standard map | General orientation |
| **Trails** | Topographic | Hiking — shows contour lines, trail markings, shelters |
| **Cycling** | Bike routes | Cycling — shows cycling infrastructure and surface quality |

### Map Controls

- **Pinch to zoom** in and out
- **Drag** to pan the map
- **Search** — Tap the search icon to find a location by name
- **Center on GPS** — Tap the location button to jump to your current position

<!-- Screenshot: Region selector map view with map style picker -->
> **[Screenshot placeholder]** *Region selector map with Trails style selected, showing topographic contours*

## Selecting a Region

1. **Navigate to the area** you want to download
2. **Tap "Select Region"** — a blue rectangle appears on the map
3. **Adjust the rectangle** by dragging the edges to cover exactly the area you need
4. **Review the estimate** displayed below the selection:
   - Area coverage (km²)
   - Estimated tile count
   - Estimated download size

<!-- Screenshot: Region selection rectangle on map with size estimate -->
> **[Screenshot placeholder]** *Blue selection rectangle over a mountainous area with "~2,400 tiles, ~45 MB" estimate shown*

## Download Configuration

After selecting your region:

1. **Region name** — Enter a descriptive name (e.g., "Yosemite Valley", "Blue Mountains")
2. **Tile server** — Choose your preferred map style:
   - **OpenTopoMap** (recommended for hiking)
   - **CyclOSM** (recommended for cycling)
   - **OpenStreetMap** (general purpose)
3. **Zoom levels** — Adjust the min/max zoom (8 to 18, default: 12–16)
   - Lower zoom = wider overview (less detail, fewer tiles)
   - Higher zoom = close-up detail (more tiles, larger download)
4. **Contour lines** — Toggle on/off (included by default)
5. **Tap "Download Region"** to begin

Trail data is downloaded with the map, so you can plan routes with turn-by-turn directions in this region
offline.

A region can have up to 100,000 map tiles: about 110 × 110 km in the Alps at zoom levels 12–16, or 28 × 28 km
at 12–18. If the area is larger, or crosses the 180° line of longitude (for example in Fiji), OpenHiker says
so in place of the size estimate and does not download it. Choose a smaller area or a lower maximum zoom, or
an area on one side of the line.

Route planning needs trail data, which OpenHiker only gets for areas up to 10,000 km² (100 × 100 km). A
larger region has the map only.

## During Download

- A progress bar shows the download status
- Tiles are downloaded at a polite rate (50ms between tiles) to respect the tile server's usage policy
- You can continue using the app while downloading
- Downloads can be cancelled if needed

A tile that fails because of the network or a busy server is asked for again up to three times. If some
tiles still cannot be had, or the network is lost midway, the region is saved without them, and an alert
says how many are missing and why. You do not have to download it again: OpenHiker keeps trying to get them
while it is open. The region list shows how many are still missing and, once OpenHiker has tried again, why
it did not get them, for example because the map server has a problem. If your device is the problem, the
list says so instead, with what to do: free some space when the storage is full, or delete the region and
download it again when its map file is missing or damaged.

If the map server fails for many tiles, or asks for a pause that OpenHiker cannot wait out, OpenHiker waits
at least 15 minutes before it tries again by itself, also if you open the app again. It waits as long as
the server asked for, but never more than 5 hours. While a pause lasts it completes no region, and the list
says that a map server asked for one.

If no tile arrives at all, the download fails and an alert says why. Without a connection this can take up
to five minutes. Start the download again when you are back online.

## After Download

Your region appears in the **Downloaded** tab. From there you can:

- Transfer it to your Apple Watch
- Plan routes within the region
- Share it with nearby devices via peer-to-peer transfer

If the iPhone cannot read its list of downloaded regions, an orange banner above the list says so. The map
files are still on the iPhone, but until the list can be read, regions cannot be downloaded, received,
renamed or deleted: the app never writes a new list over one it could not read. A download, rename or
delete that fails shows the reason in an alert.

## Quick Download from Navigation

While in the **Navigate** tab, you can tap the download button to save the currently visible area as a new region — useful for quickly caching the map around your current location.

## Storage Tips

- A typical hiking region (50 km², zoom 8–16) is about 5–15 MB
- Higher max zoom levels significantly increase download size
- Zoom 16 is usually sufficient for trail navigation
- Zoom 18 provides street-level detail but takes more storage
- Delete regions you no longer need from the Downloaded tab to free space
