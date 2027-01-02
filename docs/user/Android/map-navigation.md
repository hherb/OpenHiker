# Map & Navigation

The **Navigate** tab is your primary map view for browsing, GPS tracking, and downloading offline regions.

## Map Display

OpenHiker uses MapLibre for map rendering with support for both online and offline tiles.

### Online Tile Sources

When connected to the internet, choose between:

| Source | Best For |
|--------|----------|
| **OpenTopoMap** | Hiking — contour lines, trails, shelters |
| **CyclOSM** | Cycling — bike routes, surface quality |
| **OSM Standard** | General — roads, POIs |

Switch tile sources using the dropdown in the map toolbar.

### Offline Maps

Once you download a region, tiles are served from the local MBTiles database — no internet needed. The map seamlessly blends online and offline tiles.

## Map Controls

- **Pinch to zoom** — Two-finger zoom in/out
- **Drag** — Pan the map
- **My Location button** — Center the map on your GPS position
- **Compass toggle** — Switch between north-up and heading-up (map rotates with your direction)

### GPS Position

Your position appears as a **blue dot with an arrow** showing your heading direction.

<!-- Screenshot: Android map with GPS position -->
> **[Screenshot placeholder]** *Android map showing OpenTopoMap tiles with blue GPS dot, heading arrow, and region boundary overlay*

## Region Boundaries

Downloaded regions are shown as **blue-outlined polygons** on the map, so you can see which areas you have available offline.

## Downloading a Region

### Quick Download

1. Navigate to the area you want to save
2. Tap the **download button** (floating action button)
3. A **bottom sheet** appears with configuration:
   - **Region name** — Enter a descriptive name
   - **Tile server** — OpenTopoMap, CyclOSM, or OSM Standard
   - **Min/Max zoom** — Adjust with sliders (default: 12-16)
   - **Estimated tile count** — Updates as you adjust settings
4. Tap **Download**

### Choosing an Area

1. In the **Regions** tab, tap **+**. The map opens where the main map was last
2. Find the area: scroll and zoom, or type a name into **Search for a place** and tap a result. The search
   needs a network connection and sends the text to your phone's search service (Google's on most phones). On
   a phone without such a service the search field is not shown
3. Tap **Select Area** and drag a rectangle over the area. A tap without dragging selects the middle of the
   map. The area stays selected when you move the map; tap **Select Area** again to draw a new one
4. Drag the sheet at the bottom up to set the name, the zoom levels and the tile server
5. Tap **Download**, check the summary and tap **Download** again

### Largest Area

A region can have up to 100,000 map tiles: about 110 × 110 km in the Alps at zoom levels 12–16, or 28 × 28 km
at 12–18. If the area is larger, or crosses the 180° line of longitude (for example in Fiji), OpenHiker says
so in place of the size estimate and does not download it. Choose a smaller area or a lower maximum zoom, or
an area on one side of the line.

Route planning needs trail data, which OpenHiker only gets for areas up to 10,000 km² (100 × 100 km). A
larger region has the map only.

### During Download

- A progress bar shows tiles downloaded and percentage
- You can cancel the download at any time
- Downloads run in the background — you can use other parts of the app
- If some tiles cannot be had, the region is saved without them. OpenHiker keeps trying to get them in the
  background, also while the app is closed. Opening the app makes it try at once, unless the map server failed
  for many tiles or ended the download by asking for a pause less than 15 minutes ago, or a longer pause it
  asked for is not over yet. OpenHiker remembers a pause for 5 hours at most. While it lasts, no region is
  completed, and the region list says that a map server asked for a pause

<!-- Screenshot: Download bottom sheet -->
> **[Screenshot placeholder]** *Bottom sheet showing region name "Blue Ridge", tile server OpenTopoMap, zoom 12-16, estimated 3,200 tiles, with a Download button*

## Managing Regions

Go to the **Regions** tab to see all downloaded regions:

Each region card shows:
- Name
- Area coverage
- Tile count and file size
- How many map tiles are still missing, if any, and, once OpenHiker has tried again, why it did not get them,
  for example because the map server has a problem. If the phone keeps OpenHiker from adding them, the card says
  so instead, and what to do: free some space when the storage is full, or delete the region and download it
  again when its map file is missing or damaged
- Zoom range

Actions:
- **"View on map"** — Centers the map on that region
- **Swipe to delete** — With confirmation dialog
- **Storage summary** — Total storage used shown at the top

## Camera Position Persistence

The map remembers your last viewed position and zoom level, restoring it when you relaunch the app.
