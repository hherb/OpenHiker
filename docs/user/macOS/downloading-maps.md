# Downloading Maps

The **Regions** section lets you browse the map, select an area, and download tiles for offline use.

## Browsing the Map

The interactive map supports three tile styles, switchable from the toolbar:

| Style | Best For |
|-------|----------|
| **Roads** | General orientation (Apple Maps) |
| **Trails** | Hiking — contour lines, trail markings, shelters (OpenTopoMap) |
| **Cycling** | Cycling infrastructure and routes (CyclOSM) |

### Map Controls

- **Scroll** to zoom in and out
- **Click and drag** to pan
- **Search** — Use the inline search field in the toolbar to find a location by name
- **Center on location** — Click the location button to jump to your current position

## Selecting a Region

1. Navigate to the area you want to download
2. Click **"Select Visible Area"** — a selection rectangle appears covering approximately 60% of the visible map
3. **Drag the handles** (8 handles: 4 corners + 4 edges) to adjust the selection precisely
4. Review the real-time estimate:
   - Tile count
   - Download size (MB/GB)
   - Area coverage (km²)

<!-- Screenshot: macOS region selection with handles -->
> **[Screenshot placeholder]** *macOS map with blue selection rectangle and 8 draggable handles, with download configuration panel on the right*

## Download Configuration

A **side panel** (300pt wide) appears with download options:

1. **Region name** — Enter a descriptive name
2. **Tile server** — OpenTopoMap (default), CyclOSM, or OpenStreetMap
3. **Zoom levels** — Adjust min/max with stepper controls (8 to 18, default: 12–16)

Click **Download Region** to begin. A progress overlay shows the percentage complete. Trail data for
route planning is downloaded with the map.

A region can have up to 100,000 map tiles: about 110 × 110 km in the Alps at zoom levels 12–16, or 28 × 28 km
at 12–18. If the area is larger, or crosses the 180° line of longitude (for example in Fiji), OpenHiker says
so in place of the size estimate and does not download it. Choose a smaller area or a lower maximum zoom, or
an area on one side of the line.

Route planning needs trail data, which OpenHiker only gets for areas up to 10,000 km² (100 × 100 km). A
larger region has the map only.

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

The region appears in the **Downloaded** section. You can:

- Plan routes within the region (double-click, or right-click → "Plan Route")
- Send it to an iPhone via P2P transfer (right-click → "Send to iPhone")
- Rename or delete it

If the Mac cannot read its list of downloaded regions, an orange banner above the list says so. The map
files are still on the Mac, but until the list can be read, regions cannot be downloaded, renamed or
deleted: the app never writes a new list over one it could not read. A rename or delete that fails shows the
reason in an alert.

## Position Persistence

The map remembers your last viewed location and restores it on relaunch.
