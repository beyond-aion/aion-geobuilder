package com.aionemu.geobuilder;

import com.aionemu.geobuilder.entries.*;
import com.aionemu.geobuilder.loaders.BrushLstLoader;
import com.aionemu.geobuilder.loaders.CgfLoader;
import com.aionemu.geobuilder.loaders.EntityLoader;
import com.aionemu.geobuilder.loaders.ObjectsLstLoader;
import com.aionemu.geobuilder.meshData.CollisionIntention;
import com.aionemu.geobuilder.meshData.MeshData;
import com.aionemu.geobuilder.meshData.MeshFace;
import com.aionemu.geobuilder.meshData.ObjectMeshData;
import com.aionemu.geobuilder.pakaccessor.PakFile;
import com.aionemu.geobuilder.utils.Matrix4f;
import com.aionemu.geobuilder.utils.PathSanitizer;
import com.aionemu.geobuilder.utils.Vector3;
import com.aionemu.geobuilder.utils.XmlParser;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.converters.PathConverter;
import org.jdom2.Document;
import org.jdom2.Element;
import org.jdom2.JDOMException;
import org.jdom2.input.SAXBuilder;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.logging.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class AionLevelsProcessor {

  @Parameter(description = "<client path>", converter = PathConverter.class, required = true)
  protected Path clientPath;

  @Parameter(names = "-lvl", description = "Limit file generation to given level ID(s) (default: all levels) Example: -lvl 110010000 -lvl 110020000", order = 1)
  protected Set<String> levelIds;

  @Parameter(names = "-w", description = "Path to server world_maps.xml or client WorldId.xml (default: client WorldId.xml)", order = 2)
  protected Path worldIdPath;

  @Parameter(names = "-o", description = "Path to the output folder", order = 3)
  protected Path outPath = Path.of("./out");

  @Parameter(names = "-am", description = "Generate all terrain materials (default: only skill-using materials)", order = 4)
  protected boolean allTerrainMaterials;

  @Parameter(names = "-do", description = "Disable oxipng optimizer (used for improved terrain PNG compression)", order = 5)
  protected boolean disableOxipng;

  @Parameter(names = "-dc", description = "Disable mesh compacting (removal of unused or duplicate vertices and degenerate or duplicate faces)", order = 6)
  protected boolean disableMeshCompacting;

  @Parameter(names = "-ds", description = "Disable mesh sorting to keep original order of vertices, faces and the face winding order", order = 7)
  protected boolean disableMeshSorting;

  @Parameter(names = "-db", description = "Disable out-of-bounds filtering (removal of entities whose world XY bounds do not overlap [0, mapSize])", order = 8)
  protected boolean disableOutOfBoundsFiltering;

  @Parameter(names = "-v", description = "Activate verbose logging", order = 9)
  protected boolean verbose;

  private static final Logger log = Logger.getLogger("GeoBuilder");
  private static final Logger oxipngLogger = Logger.getLogger("oxipng");

  static {
    System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tT [%4$s] %5$s%6$s");
    log.setUseParentHandlers(false);
    oxipngLogger.setUseParentHandlers(false);
    StreamHandler consoleHandler = new StreamHandler(System.out, new SimpleFormatter() {
      @Override
      public String format(LogRecord record) {
        String msg = super.format(record);
        boolean isTemporaryLine = msg.endsWith("\r");
        if (isTemporaryLine) // remove carriage return char temporarily to insert the "Erase in Line" ANSI escape code before it
          msg = msg.substring(0, msg.length() - 1);
        if (record.getLevel() == Level.SEVERE)
          msg = "\u001B[31m" + msg + "\u001b[0m";
        else if (record.getLevel() == Level.WARNING)
          msg = "\u001B[33m" + msg + "\u001b[0m";
        else if (record.getLevel().intValue() < Level.INFO.intValue())
          msg = "\u001B[37m" + msg + "\u001b[0m";
        return isTemporaryLine ? msg + "\033[K\r" : msg + "\033[K" + System.lineSeparator();
      }
    }) {
      @Override
      public void publish(LogRecord record) {
        super.publish(record);
        flush();
      }
    };
    consoleHandler.setLevel(Level.ALL);
    log.addHandler(consoleHandler);
    oxipngLogger.addHandler(consoleHandler);
  }

  private static final String BONE_MESH_SUFFIX = "_bone";

  private final Set<String> requiredCgfs = ConcurrentHashMap.newKeySet();
  private final Set<String> requiredDoorCgas = ConcurrentHashMap.newKeySet();
  private final Set<String> nodeCgfs = ConcurrentHashMap.newKeySet();
  private final Set<String> boneCgfs = ConcurrentHashMap.newKeySet();
  private final Set<String> boneVariantCgfs = ConcurrentHashMap.newKeySet();

  private final Set<String> processedCgfs = ConcurrentHashMap.newKeySet();
  private final Set<String> emptyCgfs = ConcurrentHashMap.newKeySet();

  protected void process() {
    log.setLevel(verbose ? Level.ALL : Level.INFO);
    oxipngLogger.setLevel(verbose ? Level.ALL : Level.WARNING);
    long time = System.currentTimeMillis();
    try {
      log.info("Loading available levels\r");
      List<LevelData> levels = findLevelsToProcess();
      if (!levels.isEmpty()) {
        if (Files.isDirectory(outPath))
          Files.list(outPath).filter(p -> p.toString().endsWith(".geo") || p.toString().endsWith(".mesh") || p.toString().endsWith(".png")).forEach(p -> p.toFile().delete());
        else
          Files.createDirectories(outPath);

        int materialsCount = CgfLoader.loadMaterials(clientPath);
        log.info("Found " + materialsCount + " materials");
        Map<String, Short> houseAddresses = loadHouseAddresses();
        processLevels(levels, houseAddresses);
        Thread terrainTask = Thread.startVirtualThread(() -> createTerrains(outPath, levels));
        List<Path> meshPaks = collectMeshFilePaths();
        Map<LevelData, Map<String, List<GeoEntry>>> geoEntriesByLevel = createMeshes(outPath, meshPaks, levels);
        createGeoFiles(outPath, levels, geoEntriesByLevel);
        if (terrainTask.isAlive()) {
          log.info("Waiting for terrain generation to finish\r");
          oxipngLogger.setLevel(verbose ? Level.ALL : Level.INFO);
          terrainTask.join();
        }
        log.info("Output folder: " + outPath.toRealPath());
        log.info("Processing time: " + (System.currentTimeMillis() - time) / 1000 + " s");
      }
    } catch (Throwable t) {
      log.log(Level.SEVERE, "", t);
    }
  }

  private List<LevelData> findLevelsToProcess() throws JDOMException, IOException {
    // Read world_maps.xml or WorldId.xml and find Levels to process
    String worldIdXml = worldIdPath == null ? "client WorldId.xml" : worldIdPath.getFileName().toString();

    Path levelsRootFolder = clientPath.resolve("Levels");
    Map<String, File> levelsByName = Files.list(levelsRootFolder)
        .map(Path::toFile)
        .filter(file -> file.isDirectory() && !file.getName().equalsIgnoreCase("common"))
        .collect(Collectors.toMap(file -> file.getName().toLowerCase(), file -> file));
    log.fine("Found " + levelsByName.size() + " levels in " + levelsRootFolder);

    // read client maps
    Document document = worldIdPath == null ? XmlParser.parse(getClientWorldIdFile()) : new SAXBuilder().build(worldIdPath.toFile());
    Element rootNode = document.getRootElement();
    boolean clientXml = rootNode.getName().equalsIgnoreCase("world_id");
    List<Element> worldIdXmlLevels = clientXml ? rootNode.getChildren("data") : rootNode.getChildren("map");
    log.fine("Validating " + worldIdXmlLevels.size() + " levels referenced in " + worldIdXml);

    List<LevelData> levels = new ArrayList<>();
    // buggy client files are normal, only log warning when we generate from server file or -lvl parameter
    Level logLevel = levelIds == null && clientXml ? Level.FINE : Level.WARNING;
    for (Element element : worldIdXmlLevels) {
      String levelId = element.getAttributeValue("id");
      String levelName = clientXml ? element.getText() : element.getAttributeValue("cName");
      File levelClientFolder = levelsByName.remove(levelName.toLowerCase());
      if (levelIds == null || levelIds.contains(levelId)) {
        if (levelClientFolder == null) {
          log.log(logLevel, "Ignoring " + levelName + ": Folder missing in " + levelsRootFolder);
        } else {
          Path clientLevelPakFile = Files.find(levelClientFolder.toPath(), 1, (p, attrs) -> attrs.isRegularFile() && p.getFileName().toString().equalsIgnoreCase("level.pak")).findAny().orElse(null);
          if (clientLevelPakFile != null)
            levels.add(new LevelData(levelId, levelName, clientLevelPakFile));
          else
            log.log(logLevel, "Ignoring " + levelName + ": Level.pak missing");
        }
      }
    }
    if (!levelsByName.isEmpty()) {
      log.fine(levelsByName.size() + " levels from " + levelsRootFolder + " were not referenced in " + worldIdXml + ": " + levelsByName.values().stream().map(File::getName).sorted(String.CASE_INSENSITIVE_ORDER).collect(Collectors.joining(", ")));
    }
    if (levels.isEmpty() && levelIds != null && levelIds.size() == 1) {
      log.info("Level " + levelIds.iterator().next() + " wasn't found or is not processable");
    } else {
      String num = levelIds == null && clientXml ? levels.size() + "" : levels.size() + "/" + (levelIds == null ? worldIdXmlLevels.size() : levelIds.size());
      log.info("Found " + num + " processable level" + (levels.size() == 1 ? "" : "s"));
    }
    return levels;
  }

  private Map<String, Short> loadHouseAddresses() throws IOException {
    log.info("Loading available house addresses\r");
    Document document = XmlParser.parse(getClientHouseAddressFile());
    Element rootNode = document.getRootElement();
    Map<String, Short> addressIdsByName = new HashMap<>();
    for (Element address : rootNode.getChildren("client_housing_address")) {
      String name = address.getChildText("name");
      short id = Short.parseShort(address.getChildText("id"));
      if (addressIdsByName.putIfAbsent(name, id) != null)
        log.warning("Duplicate house name in client_housing_address.xml: " + name);
    }
    log.info("Found " + addressIdsByName.size() + " house addresses");
    return addressIdsByName;
  }

  private ByteBuffer getClientWorldIdFile() throws IOException {
    try (PakFile pakFile = PakFile.open(clientPath.resolve("Data/World/World.pak"))) {
      return pakFile.unpak("worldid.xml");
    }
  }

  private ByteBuffer getClientHouseAddressFile() throws IOException {
    try (PakFile pakFile = PakFile.open(clientPath.resolve("Data/Housing/Housing.pak"))) {
      return pakFile.unpak("client_housing_address.xml");
    }
  }

  private void processLevels(List<LevelData> levels, Map<String, Short> houseAddresses) {
    levels.parallelStream().forEach(level -> {
      parseLevelPak(level, houseAddresses);
      level.streamAllMeshFileNames().forEach(requiredCgfs::add);
      if (level.brushMeshData != null)
        level.brushMeshData.brushEntries.forEach(e -> nodeCgfs.add(level.brushMeshData.meshFileNames.get(e.meshIndex)));
      if (level.objectMeshData != null)
        level.objectMeshData.objectEntries.forEach(e -> boneCgfs.add(level.objectMeshData.meshFiles.get(e.meshIndex)));
      for (EntityEntry entry : level.entityEntries) {
        if (entry.preferBoneMesh)
          boneCgfs.add(entry.mesh);
        else if (!(entry instanceof DoorEntry))
          entry.getAllMeshNames().forEach(nodeCgfs::add);
      }
    });
    log.info("Found " + requiredCgfs.size() + " mesh references in " + levels.size() + " level" + (levels.size() == 1 ? "" : "s"));
  }

  private void parseLevelPak(LevelData level, Map<String, Short> houseAddresses) {
    log.info(level + ": Processing " + level.clientLevelPakFile.getFileName() + '\r');
    String levelName = level.levelName.toLowerCase();
    boolean needsBrushLst = !(level.isTestLevel() || levelName.contains("system_basic") || levelName.endsWith("prison"));
    try (PakFile pakFile = PakFile.open(level.clientLevelPakFile)) {
      processPakFile(pakFile, "leveldata.xml", level, buffer -> parseLevelData(buffer, level)); // loads missionPath and useTerrain
      if (level.useTerrain)
        processPakFile(pakFile, "terrain/land_map.h32", level, buffer -> level.terrain.load(buffer, allTerrainMaterials));
      else
        log.fine(level + ": skipped loading terrain (disabled in leveldata.xml)");
      if (level.missionPath != null) {
        processPakFile(pakFile, level.missionPath, level, buffer -> level.entityEntries = EntityLoader.loadPlaceables(buffer, houseAddresses));
        // secondary door state will be generated from doors in primary state
        level.entityEntries.stream().filter(e -> e.type == EntryType.DOOR).map(e -> e.mesh).forEach(requiredDoorCgas::add);
      }
      if (pakFile.contains("brush.lst"))
        processPakFile(pakFile, "brush.lst", level, buffer -> level.brushMeshData = BrushLstLoader.load(buffer));
      else
        log.log(needsBrushLst ? Level.WARNING : Level.FINE, level + ": " + level.clientLevelPakFile + " does not contain brush.lst");
      if (pakFile.contains("objects.lst"))
        processPakFile(pakFile, "objects.lst", level, buffer -> ObjectsLstLoader.load(buffer, level));
      else
        log.fine(level + ": " + level.clientLevelPakFile + " does not contain objects.lst");
      log.info(level + ": Processing " + level.clientLevelPakFile.getFileName() + " finished\r");
    } catch (NoSuchFileException e) {
      log.warning("Cannot process " + level.clientLevelPakFile + ": " + e.getFile() + " is missing");
    } catch (Exception e) {
      log.log(Level.SEVERE, "Error processing " + level.clientLevelPakFile, e);
    }
  }

  private void parseLevelData(ByteBuffer leveldataXml, LevelData level) throws Exception {
    Element rootNode = XmlParser.parse(leveldataXml).getRootElement();
    Element levelInfo = rootNode.getChild("LevelInfo");
    int heightmapXSize = levelInfo.getAttribute("HeightmapXSize").getIntValue();
    int heightmapYSize = levelInfo.getAttribute("HeightmapYSize").getIntValue();
    int heightmapUnitSize = levelInfo.getAttribute("HeightmapUnitSize").getIntValue();
    List<Element> objects = rootNode.getChild("SurfaceTypes").getChildren();
    level.terrain = new Terrain(heightmapXSize, heightmapYSize, heightmapUnitSize);
    level.terrain.materialIds = new byte[objects.size()];
    for (int i = 0; i < objects.size(); i++) {
      String material = objects.get(i).getAttributeValue("Material").trim();
      if (!material.isEmpty()) {
        int matId = CgfLoader.getMaterialId(material);
        if (matId == -1) {
          if (level.isTestLevel())
            log.fine(level + ": Missing material: " + material);
          else
            throw new IllegalArgumentException("Missing material: " + material);
        }
        if (matId > 0xFF)
          throw new IllegalArgumentException("Encountered out of range material ID " + matId + " for " + material);
        level.terrain.materialIds[i] = (byte) matId;
      }
    }

    List<Element> vegetation = rootNode.getChild("Vegetation").getChildren();
    if (!vegetation.isEmpty()) {
      level.objectMeshData = new ObjectMeshData();
      level.objectMeshData.meshFiles = new ArrayList<>(vegetation.size());
      for (Element element : vegetation) {
        level.objectMeshData.meshFiles.add(PathSanitizer.sanitize(element.getAttributeValue("FileName")));
      }
    }

    Element mission = rootNode.getChild("Missions").getChild("Mission");
    level.missionPath = Objects.requireNonNull(mission.getAttributeValue("File"));
    level.useTerrain = mission.getChild("LevelOption").getChild("Initialize").getAttribute("Render_Terrain").getFloatValue() != 0;
  }

  private void processPakFile(PakFile pakFile, String fileName, LevelData level, ThrowingConsumer<ByteBuffer> consumer) {
    log.fine(level + ": Processing " + fileName + '\r');
    try {
      consumer.consume(pakFile.unpak(fileName));
      log.fine(level + ": Processing " + fileName + " finished\r");
    } catch (Exception e) {
      log.log(Level.SEVERE, level + ": Error processing " + fileName, e);
    }
  }

  private List<Path> collectMeshFilePaths() throws IOException {
    log.info("Collecting mesh file paths\r");
    List<Path> clientMeshFiles = findMeshPaks("Levels/common", "Levels/idabpro", "Objects");

    if (clientMeshFiles.isEmpty())
      log.warning("Found no mesh archives in the Aion client");
    else
      log.info("Found " + clientMeshFiles.size() + " mesh archives");

    return clientMeshFiles;
  }

  private List<Path> findMeshPaks(String... rootFolders) throws IOException {
    List<Path> meshPaks = new ArrayList<>();
    for (String relativeFolderPath : rootFolders) {
      Path folder = clientPath.resolve(relativeFolderPath);
      if (!Files.isDirectory(folder))
        throw new NotDirectoryException(folder.toString());
      Files.find(folder, Integer.MAX_VALUE, (path, attributes) -> attributes.isRegularFile() && (path.toString().matches(".+_Mesh.*\\.pak") || path.getFileName().toString().equalsIgnoreCase("idabpro.pak")))
          .forEach(meshPaks::add);
    }
    return meshPaks;
  }

  private Map<LevelData, Map<String, List<GeoEntry>>> createMeshes(Path outputFolder, List<Path> meshPaks, List<LevelData> levels) throws IOException {
    if (requiredCgfs.isEmpty()) {
      log.info("No referenced meshes, skipping generating mesh file");
      return Collections.emptyMap();
    }
    log.info("Generating mesh file\r");
    AtomicInteger totalMeshes = new AtomicInteger(requiredCgfs.size());
    Map<String, List<MeshData>> availableMeshes = new ConcurrentHashMap<>();
    Map<String, Vector3[]> doorInitialBounds = new ConcurrentHashMap<>();
    Map<String, Vector3[]> doorMeshBounds = new ConcurrentHashMap<>();
    meshPaks.parallelStream().forEach(meshPakFile -> {
      if (requiredCgfs.isEmpty())
        return;
      try (PakFile pakFile = PakFile.open(meshPakFile, clientPath)) {
        processCgfFiles(pakFile, availableMeshes, totalMeshes, doorInitialBounds, doorMeshBounds);
      } catch (Exception e) {
        log.log(Level.SEVERE, "", e);
      }
    });
    removeUnreachableDoors(levels, availableMeshes, doorInitialBounds, doorMeshBounds);
    AtomicInteger removedOrphans = new AtomicInteger();
    Map<LevelData, Map<String, List<GeoEntry>>> geoEntriesByLevel = collectGeoEntries(levels, availableMeshes, removedOrphans);
    List<String> missingMeshes = new ArrayList<>(requiredCgfs);
    int processedCount = processedCgfs.size() + missingMeshes.size();
    if (processedCount != totalMeshes.get()) // should only happen on parsing/processing error
      log.warning("Only " + processedCount + " of " + totalMeshes + " meshes have been successfully processed!");
    log.info("Found " + availableMeshes.size() + " valid meshes of " + totalMeshes + " total (skipped " + emptyCgfs.size() + " empty, "
      + removedOrphans.get() + " out-of-bounds, and " + missingMeshes.size() + " missing ones)");
    if (!missingMeshes.isEmpty()) {
      Set<String> missingTownGrowthMeshes = levels.stream().flatMap(l -> l.entityEntries.stream().flatMap(e -> e instanceof TownEntry townEntry ? townEntry.getHigherLevelMeshNames() : Stream.empty())).filter(missingMeshes::contains).collect(Collectors.toSet());
      Set<String> missingTestLevelMeshes = levels.stream().filter(LevelData::isTestLevel).flatMap(LevelData::streamAllMeshFileNames).filter(missingMeshes::contains).collect(Collectors.toSet());
      if (!missingTownGrowthMeshes.isEmpty()) {
        log.fine(missingTownGrowthMeshes.size() + " missing meshes are optional town growth meshes");
      }
      if (!missingTestLevelMeshes.isEmpty()) {
        log.fine(missingTestLevelMeshes.size() + " missing meshes are on test maps: " + missingTestLevelMeshes.stream().sorted().collect(Collectors.joining(", ")));
      }
      missingMeshes.removeAll(missingTownGrowthMeshes);
      missingMeshes.removeAll(missingTestLevelMeshes);
      if (!missingMeshes.isEmpty()) {
        log.warning(missingMeshes.size() + " missing meshes may exist in an unscanned archive: " + missingMeshes.stream().sorted().collect(Collectors.joining(", ")));
      }
    }
    if (!disableMeshCompacting)
      compact(availableMeshes.values());

    log.info("Merging duplicate meshes\r");
    if (!disableMeshSorting) {
      availableMeshes.values().parallelStream().forEach(m -> {
        m.forEach(MeshData::sort); // this helps find duplicates
        m.sort(null);
      });
    }
    Map<List<MeshData>, String> uniqueMeshes = availableMeshes.entrySet().stream()
        .sorted(Map.Entry.comparingByKey()) // sort to generate .mesh files with deterministic, comparable hashes
        .collect(Collectors.groupingBy(Map.Entry::getValue, LinkedHashMap::new, Collectors.mapping(Map.Entry::getKey, Collectors.joining("|"))));
    int duplicateCount = availableMeshes.size() - uniqueMeshes.size();
    String meshes = uniqueMeshes.size() + " unique meshes (" + duplicateCount + " duplicates have been merged)";
    log.info("Writing " + meshes + '\r');

    Path meshFile = outputFolder.resolve("models.mesh");
    try (DataOutputStream stream = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(meshFile)))) {
      uniqueMeshes.forEach((data, paths) -> writeMeshes(paths, data, stream));
    }
    log.info("Created " + meshFile.getFileName() + " with " + meshes);
    return geoEntriesByLevel;
  }

  private void compact(Collection<List<MeshData>> meshes) {
    log.info("Compacting meshes\r");
    AtomicInteger oldSize = new AtomicInteger(), newSize = new AtomicInteger();
    meshes.parallelStream().forEach(modelMeshes -> {
      modelMeshes.forEach(meshData -> {
        oldSize.addAndGet(meshData.getSize());
        meshData.compact();
      });
      mergeCompatibleMeshes(modelMeshes);
      modelMeshes.forEach(meshData -> newSize.addAndGet(meshData.getSize()));
    });
    log.info("Compacted meshes to " + Math.round(10000f * newSize.get() / oldSize.get()) / 100f + " % of their original size (before: " + (oldSize.get() / 1024 / 1024) + " MiB, after: " + (newSize.get() / 1024 / 1024) + " MiB)");
  }

  private void mergeCompatibleMeshes(List<MeshData> modelMeshes) {
    if (modelMeshes.size() < 2)
      return;
    Map<Integer, List<MeshData>> byKey = new LinkedHashMap<>();
    for (MeshData meshData : modelMeshes) {
      int key = (meshData.materialId << 16) | meshData.collisionIntention;
      byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(meshData);
    }
    if (byKey.size() == modelMeshes.size())
      return;
    modelMeshes.clear();
    for (List<MeshData> group : byKey.values()) {
      if (group.size() == 1) {
        modelMeshes.add(group.getFirst());
        continue;
      }
      group.sort(Comparator.comparingInt((MeshData m) -> m.vertices.size()).reversed());
      List<MeshData> mergedGroup = new ArrayList<>();
      for (MeshData candidate : group) {
        boolean merged = false;
        for (int i = 0; i < mergedGroup.size(); i++) {
          MeshData target = mergedGroup.get(i);
          MeshData combined = MeshData.merge(target, candidate);
          if (combined.vertices.size() <= 0xFFFF && combined.faces.size() <= 0xFFFF && combined.getSize() <= target.getSize() + candidate.getSize()) {
            mergedGroup.set(i, combined);
            merged = true;
            break;
          }
        }
        if (!merged)
          mergedGroup.add(candidate);
      }
      modelMeshes.addAll(mergedGroup);
    }
  }

  private void createTerrains(Path outputFolder, List<LevelData> levels) {
    log.info("Generating terrain files" + (disableOxipng ? '\r' : " using oxipng optimization"));
    Set<String> skipped = ConcurrentHashMap.newKeySet();
    Map<TerrainKey<ShortBuffer>, Terrain.Heightmap> heightmaps = new ConcurrentHashMap<>();
    Map<TerrainKey<ByteBuffer>, Terrain.Heightmap> materials = new ConcurrentHashMap<>();
    levels.parallelStream().forEach(level -> {
      if (!level.useTerrain) {
        skipped.add(level.levelId);
        return;
      }
      heightmaps.compute(new TerrainKey<>(level.terrain.heightmapXSize, level.terrain.heightmapYSize, level.terrain.heightmap), (k, heightmap) -> {
        if (heightmap == null)
          heightmap = level.terrain.createHeightmap();
        heightmap.fileNames.add(level.levelId);
        return heightmap;
      });
      if (level.terrain.materials != null) {
        materials.compute(new TerrainKey<>(level.terrain.heightmapXSize, level.terrain.heightmapYSize, level.terrain.materials), (k, matmap) -> {
          if (matmap == null)
            matmap = level.terrain.createMaterialmap();
          matmap.fileNames.add(level.levelId);
          return matmap;
        });
      }
    });
    Stream.concat(heightmaps.values().stream(), materials.values().stream())
        .parallel()
        .forEach(heightmap -> heightmap.write(outputFolder, disableOxipng, oxipngLogger));
    log.info("Created " + heightmaps.size() + " unique heightmaps and " + materials.size() + " unique material maps" + (skipped.isEmpty() ? "" : " (skipped " + skipped.size() + " levels with disabled terrain: " + skipped.stream().sorted().collect(Collectors.joining(", ")) + ")"));
  }

  private void createGeoFiles(Path outputFolder, List<LevelData> levels, Map<LevelData, Map<String, List<GeoEntry>>> geoEntriesByLevel) {
    log.info("Generating geo files\r");
    Set<String> skipped = ConcurrentHashMap.newKeySet();
    AtomicInteger i = new AtomicInteger();
    levels.parallelStream().forEach(level -> {
      try {
        Map<String, List<GeoEntry>> entriesByMesh = geoEntriesByLevel.getOrDefault(level, Collections.emptyMap());
        if (createGeoFile(outputFolder, level, entriesByMesh)) {
          log.info("[" + i.incrementAndGet() + "/" + (levels.size() - skipped.size()) + "] " + level.levelName + ": " + level.levelId + ".geo Done\r");
        } else {
          skipped.add(level.levelId);
        }
      } catch (Exception e) {
        log.log(Level.SEVERE, "Error generating " + level.levelId + ".geo", e);
      }
    });
    log.info("Created " + i.get() + " geo file" + (i.get() == 1 ? "" : "s") + (skipped.isEmpty() ? "" : " (skipped " + skipped.size() + " levels without entities: " + skipped.stream().sorted().collect(Collectors.joining(", ")) + ")"));
    int notGenerated = levels.size() - i.get() - skipped.size();
    if (notGenerated != 0)
      log.warning(notGenerated + " file" + (notGenerated == 1 ? "" : "s") + " could not be generated.");
  }

  private boolean createGeoFile(Path outputFolder, LevelData level, Map<String, List<GeoEntry>> entriesByMesh) throws IOException {
    if (entriesByMesh.isEmpty()) {
      return false;
    }
    Path geoFile = outputFolder.resolve(level.levelId + ".geo");
    try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(geoFile)))) {
      for (Map.Entry<String, List<GeoEntry>> group : entriesByMesh.entrySet()) {
        byte[] nameBytes = group.getKey().getBytes(StandardCharsets.US_ASCII);
        if (nameBytes.length > 0xFFFF)
          throw new IOException("Mesh name too long (" + nameBytes.length + "): " + group.getKey());
        List<GeoEntry> entries = group.getValue();
        if (entries.size() > 0xFFFF)
          throw new IOException("Too many .geo entries (" + entries.size() + ") for " + group.getKey());

        out.writeShort(nameBytes.length);
        out.write(nameBytes);
        out.writeShort(entries.size());
        for (GeoEntry entry : entries) {
          writeGeoEntry(out, entry);
        }
      }
    }
    return true;
  }

  private Map<LevelData, Map<String, List<GeoEntry>>> collectGeoEntries(List<LevelData> levels, Map<String, List<MeshData>> availableMeshes,
      AtomicInteger removedOrphans) {
    Map<String, Vector3[]> meshBounds = new HashMap<>(disableOutOfBoundsFiltering ? 0 : availableMeshes.size());
    if (!disableOutOfBoundsFiltering) {
      for (Map.Entry<String, List<MeshData>> entry : availableMeshes.entrySet()) {
        Vector3[] bounds = computeBounds(entry.getValue());
        if (bounds != null)
          meshBounds.put(entry.getKey(), bounds);
      }
    }

    Map<LevelData, Map<String, List<GeoEntry>>> geoEntriesByLevel = new ConcurrentHashMap<>(levels.size());
    AtomicInteger excludedOob = new AtomicInteger();
    levels.parallelStream().forEach(level -> {
      Map<String, List<GeoEntry>> entries = collectGeoEntries(level, meshBounds, excludedOob);
      if (!entries.isEmpty())
        geoEntriesByLevel.put(level, entries);
    });
    if (excludedOob.get() > 0) {
      Set<String> referencedMeshes = new HashSet<>();
      geoEntriesByLevel.forEach((level, entries) -> {
        referencedMeshes.addAll(entries.keySet());
        for (EntityEntry entry : level.entityEntries)
          if (entry instanceof TownEntry townEntry && entries.containsKey(townEntry.mesh))
            townEntry.getHigherLevelMeshNames().forEach(referencedMeshes::add);
      });
      int before = availableMeshes.size();
      availableMeshes.keySet().retainAll(referencedMeshes);
      removedOrphans.set(before - availableMeshes.size());
      log.info("Excluded " + excludedOob.get() + " out-of-bounds entr" + (excludedOob.get() == 1 ? "y" : "ies"));
    }
    return geoEntriesByLevel;
  }

  private Map<String, List<GeoEntry>> collectGeoEntries(LevelData level, Map<String, Vector3[]> meshBounds, AtomicInteger excludedOob) {
    Map<String, List<GeoEntry>> entriesByMesh = new LinkedHashMap<>();
    int worldXSize = level.terrain == null ? 0 : level.terrain.heightmapXSize * level.terrain.heightmapUnitSize;
    int worldYSize = level.terrain == null ? 0 : level.terrain.heightmapYSize * level.terrain.heightmapUnitSize;
    BiConsumer<String, GeoEntry> addEntry = (mesh, entry) -> {
      if (!disableOutOfBoundsFiltering && isOutOfBounds(meshBounds.get(mesh), entry, worldXSize, worldYSize)) {
        excludedOob.incrementAndGet();
        log.fine(level + ": skipping out-of-bounds " + mesh + " at (" + entry.posX() + ", " + entry.posY() + ", " + entry.posZ() + ")");
        return;
      }
      entriesByMesh.computeIfAbsent(mesh, k -> new ArrayList<>()).add(entry);
    };

    // brushes
    if (level.brushMeshData != null) {
      for (BrushEntry entry : level.brushMeshData.brushEntries) {
        String mesh = level.brushMeshData.meshFileNames.get(entry.meshIndex);
        if (shouldSkip(mesh, level))
          continue;
        float[] m = entry.matrix;
        addEntry.accept(mesh,
          new GeoEntry(m[3], m[7], m[11], m[0], m[1], m[2], m[4], m[5], m[6], m[8], m[9], m[10], 1, 1, 1, // scale, always 1 in brushList
            entry.type.getId(), entry.eventType, (byte) 0));
      }
    }

    // vegetation
    if (level.objectMeshData != null) {
      for (ObjectEntry entry : level.objectMeshData.objectEntries) {
        String mesh = level.objectMeshData.meshFiles.get(entry.meshIndex);
        if (boneVariantCgfs.contains(mesh))
          mesh += BONE_MESH_SUFFIX;
        if (shouldSkip(mesh, level))
          continue;
        Matrix4f m = Matrix4f.createRotationMatrix(entry.rotX, entry.rotY, entry.rotZ);
        addEntry.accept(mesh,
          new GeoEntry(entry.x, entry.y, entry.z, m, entry.scale, entry.scale, entry.scale, entry.type.getId(), (short) 0, (byte) 0));
      }
    }

    for (EntityEntry entry : level.entityEntries) {
      if (entry instanceof HouseEntry houseEntry) {
        Matrix4f m = null;
        for (String mesh : houseEntry.meshes) {
          if (shouldSkip(mesh, level))
            continue;
          if (m == null)
            m = houseEntry.getMatrix();
          byte typeId = mesh.equalsIgnoreCase(houseEntry.mesh) ? EntryType.HOUSE_DOOR.getId() : houseEntry.type.getId();
          addEntry.accept(mesh,
            new GeoEntry(houseEntry.pos.x, houseEntry.pos.y, houseEntry.pos.z, m, houseEntry.scale.x, houseEntry.scale.y, houseEntry.scale.z, typeId,
              houseEntry.address, (byte) 0));
        }
      } else {
        String mesh = entry instanceof DoorEntry doorEntry ? entry.mesh + doorEntry.suffix
          : entry.preferBoneMesh && boneVariantCgfs.contains(entry.mesh) ? entry.mesh + BONE_MESH_SUFFIX : entry.mesh;
        if (entry instanceof DoorEntry ? (shouldSkip(entry.mesh, level) || (!mesh.equals(entry.mesh) && shouldSkip(mesh, level))) : shouldSkip(mesh, level))
          continue;
        short id = entry instanceof TownEntry townEntry ? (short) townEntry.townId : (short) entry.entityId;
        byte extra = entry instanceof TownEntry townEntry ? (byte) townEntry.level : (byte) 0;
        addEntry.accept(mesh,
          new GeoEntry(entry.pos.x, entry.pos.y, entry.pos.z, entry.getMatrix(), entry.scale.x, entry.scale.y, entry.scale.z, entry.type.getId(), id,
            extra));
      }
    }

    return entriesByMesh;
  }

  private boolean shouldSkip(String meshFileName, LevelData level) {
    if (!processedCgfs.contains(meshFileName)) { // skip missing cgf
      if (!requiredCgfs.contains(meshFileName))
        log.warning(level + ": " + meshFileName + " was not processed");
      return true;
    }
    return emptyCgfs.contains(meshFileName);
  }

  private void writeGeoEntry(DataOutputStream out, GeoEntry e) throws IOException {
    if ((e.typeId() & 0x80) != 0)
      throw new IOException("typeId uses reserved bit 7: " + e.typeId());
    boolean unitScale = e.scaleX() == 1f && e.scaleY() == 1f && e.scaleZ() == 1f;
    out.writeFloat(e.posX());
    out.writeFloat(e.posY());
    out.writeFloat(e.posZ());
    out.writeFloat(e.m00());
    out.writeFloat(e.m01());
    out.writeFloat(e.m02());
    out.writeFloat(e.m10());
    out.writeFloat(e.m11());
    out.writeFloat(e.m12());
    out.writeFloat(e.m20());
    out.writeFloat(e.m21());
    out.writeFloat(e.m22());
    out.writeByte(unitScale ? e.typeId() | 0x80 : e.typeId()); // bit 7: scale (1,1,1) omitted (>90% of entries)
    if (!unitScale) {
      out.writeFloat(e.scaleX());
      out.writeFloat(e.scaleY());
      out.writeFloat(e.scaleZ());
    }
    out.writeShort(e.id());
    out.writeByte(e.extra());
  }

  private void processCgfFiles(PakFile pakFile, Map<String, List<MeshData>> availableMeshes, AtomicInteger totalMeshes,
      Map<String, Vector3[]> doorInitialBounds, Map<String, Vector3[]> doorMeshBounds) {
    pakFile.getFileNames().parallelStream().forEach(name -> {
      if (!requiredCgfs.remove(name)) // not a required cgf or might also be a duplicate which has already been processed
        return;
      try {
        boolean isDoor = requiredDoorCgas.contains(name);
        boolean isNode = nodeCgfs.contains(name);
        boolean isBone = boneCgfs.contains(name);
        CgfLoader loader = new CgfLoader();
        ByteBuffer file = pakFile.unpak(name);
        loader.load(file, isDoor || isBone);
        List<MeshData> meshes = new ArrayList<>();
        boolean hasBoneMeshes = isBone && loader.hasCollidableBoneMeshes();
        if (isDoor) {
          loader.traverseNodes(meshes);
        } else if (isNode) {
          loader.traverseNodeMeshes(meshes);
          if (isBone && hasBoneMeshes) {
            List<MeshData> boneMeshes = new ArrayList<>();
            loader.traverseBoneMeshes(boneMeshes);
            String boneMeshName = name + BONE_MESH_SUFFIX;
            if (!boneMeshes.isEmpty() && availableMeshes.putIfAbsent(boneMeshName, boneMeshes) == null) {
              if (BrushLstLoader.EVENT_MESHES.contains(name))
                boneMeshes.forEach(mesh -> mesh.collisionIntention |= CollisionIntention.EVENT.getId());
              boneVariantCgfs.add(name);
              processedCgfs.add(boneMeshName);
              totalMeshes.incrementAndGet();
            }
          }
        } else if (isBone && hasBoneMeshes) {
          loader.traverseBoneMeshes(meshes);
        } else {
          loader.traverseNodeMeshes(meshes);
        }
        if (meshes.size() > 0) {
          if (availableMeshes.putIfAbsent(name, meshes) != null) // should never happen
            throw new IOException("Duplicate mesh name: " + name);
          if (isDoor) {
            Vector3[] initialBounds = loader.getInitialPhysicsBounds();
            if (initialBounds != null)
              doorInitialBounds.put(name, initialBounds);
            Vector3[] meshBounds = computeBounds(meshes);
            if (meshBounds != null)
              doorMeshBounds.put(name, meshBounds);
            CgfLoader loaderState2 = loader.cloneAtTime(999999, file);
            List<MeshData> meshes2 = new ArrayList<>();
            loaderState2.traverseNodes(meshes2);
            String doorNameSecondaryState = name + "_state2";
            if (!meshes2.isEmpty() && availableMeshes.putIfAbsent(doorNameSecondaryState, meshes2) == null) {
              Vector3[] meshBounds2 = computeBounds(meshes2);
              if (meshBounds2 != null)
                doorMeshBounds.put(doorNameSecondaryState, meshBounds2);
              if (BrushLstLoader.EVENT_MESHES.contains(name))
                meshes2.forEach(mesh -> mesh.collisionIntention |= CollisionIntention.EVENT.getId());
              processedCgfs.add(doorNameSecondaryState);
              totalMeshes.incrementAndGet();
            } else if (meshes2.isEmpty()) {
              emptyCgfs.add(doorNameSecondaryState);
              processedCgfs.add(doorNameSecondaryState);
              totalMeshes.incrementAndGet();
            }
          }
          if (BrushLstLoader.EVENT_MESHES.contains(name))
            meshes.forEach(mesh -> mesh.collisionIntention |= CollisionIntention.EVENT.getId());
        } else {
          emptyCgfs.add(name);
        }
        processedCgfs.add(name);
        log.info("[" + processedCgfs.size() + "/" + totalMeshes + "] meshes processed\r");
      } catch (Exception e) {
        throw new RuntimeException("Error processing " + name, e);
      }
    });
  }

  private void writeMeshes(String path, List<MeshData> data, DataOutputStream stream) {
    try {
      byte[] nameBytes = path.getBytes(StandardCharsets.US_ASCII);
      if (nameBytes.length > 0xFFFF)
        throw new IOException("Data doesn't fit in short (nameBytes.length = " + nameBytes.length + ")");
      stream.writeShort(nameBytes.length);
      stream.write(nameBytes);
      if (data.size() > 0xFF)
        throw new IOException("Data doesn't fit in byte (data.size() = " + data.size() + ")");
      stream.writeByte(data.size());
      for (MeshData mesh : data) {
        if (mesh.vertices.size() > 0xFFFF)
          throw new IOException("Data doesn't fit in short (mesh.vertices.size() = " + mesh.vertices.size() + ")");
        stream.writeShort(mesh.vertices.size());
        for (Vector3 vec : mesh.vertices) {
          stream.writeFloat(vec.x);
          stream.writeFloat(vec.y);
          stream.writeFloat(vec.z);
        }
        if (mesh.faces.size() > 0xFFFF)
          throw new IOException("Data doesn't fit in short (mesh.faces.size() = " + mesh.faces.size() + ")");
        stream.writeShort(mesh.faces.size());
        int maxIndex = mesh.getMaxFaceVertexIndex();
        if (maxIndex > 0xFFFF)
          throw new IOException("MeshFace index " + maxIndex + " doesn't fit in short");
        if (maxIndex > 0xFF) {
          stream.writeByte(2);
          for (MeshFace face : mesh.faces) {
            stream.writeShort(face.v0);
            stream.writeShort(face.v1);
            stream.writeShort(face.v2);
          }
        } else {
          stream.writeByte(1);
          for (MeshFace face : mesh.faces) {
            stream.writeByte(face.v0);
            stream.writeByte(face.v1);
            stream.writeByte(face.v2);
          }
        }
        stream.writeByte(mesh.materialId);
        stream.writeByte(mesh.collisionIntention);
      }
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * The client's {@code DoorObject} never sets {@code CAnimObject} flag {@code 0x8}, so {@code CAnimObject::UpdatePhysics}
   * updates each part's transform and bounding box via {@code pe_params_part} without calling {@code RepositionEntity}.
   * The door therefore stays registered only in the 4 m × 4 m {@code CPhysicalWorld} entity grid cells of its initial
   * {@code AddGeometry} placement (untransformed node geometry at the entity origin). If the actual transformed geometry
   * does not overlap those grid cells in XY, {@code CLivingEntity::Step}'s {@code GetEntitiesAround} never returns the door
   * and players walk straight through it.
   * <p>
   * Example: {@code objects/npc/level_object/idyun_bridge/idyun_bridge_01a.cga} (Door {@code 145} in maps {@code 300280000} and
   * {@code 300620000}, placed at {@code (219.37, 530.61, 192.31)}) stays in grid cells {@code X=[192..248], Y=[520..544]},
   * while its transformed {@code Box01} geometry sits at {@code X=[204.8..256.5], Y=[556.3..575.4]}.
   */
  private void removeUnreachableDoors(List<LevelData> levels, Map<String, List<MeshData>> availableMeshes, Map<String, Vector3[]> doorInitialBounds,
    Map<String, Vector3[]> doorMeshBounds) {
    Set<String> removedMeshes = new HashSet<>();
    for (LevelData level : levels) {
      level.entityEntries.removeIf(entry -> {
        if (!(entry instanceof DoorEntry door))
          return false;
        String meshName = door.mesh + door.suffix;
        Vector3[] initialBounds = doorInitialBounds.get(door.mesh);
        Vector3[] physBounds = doorMeshBounds.get(meshName);
        if (initialBounds != null && physBounds != null && isDisjointFromEntityGrid(door, initialBounds, physBounds)) {
          log.fine(level + ": skipping unreachable door " + door.name + " (id=" + door.entityId + ", mesh=" + meshName + ")");
          removedMeshes.add(meshName);
          return true;
        }
        return false;
      });
    }
    if (removedMeshes.isEmpty())
      return;
    Set<String> stillReferenced = new HashSet<>();
    for (LevelData level : levels) {
      level.streamAllMeshFileNames().forEach(stillReferenced::add);
      for (EntityEntry entry : level.entityEntries)
        if (entry instanceof DoorEntry door)
          stillReferenced.add(door.mesh + door.suffix);
    }
    for (String meshName : removedMeshes)
      if (!stillReferenced.contains(meshName))
        availableMeshes.remove(meshName);
  }

  private static boolean isDisjointFromEntityGrid(DoorEntry door, Vector3[] initialBounds, Vector3[] physBounds) {
    Matrix4f m = door.getMatrix();
    float[] initXY = transformBoundsXY(initialBounds, m, door.pos, door.scale);
    float gridMinX = (float) Math.floor(initXY[0] / 4f) * 4f;
    float gridMinY = (float) Math.floor(initXY[1] / 4f) * 4f;
    float gridMaxX = ((float) Math.floor(initXY[2] / 4f) + 1f) * 4f;
    float gridMaxY = ((float) Math.floor(initXY[3] / 4f) + 1f) * 4f;
    float[] physXY = transformBoundsXY(physBounds, m, door.pos, door.scale);
    return physXY[2] < gridMinX || physXY[0] > gridMaxX || physXY[3] < gridMinY || physXY[1] > gridMaxY;
  }

  private static boolean isOutOfBounds(Vector3[] bounds, GeoEntry e, float worldXSize, float worldYSize) {
    if (bounds == null || worldXSize <= 0f || worldYSize <= 0f)
      return false;
    float[] xy = transformBoundsXY(bounds, e.m00(), e.m01(), e.m02(), e.m10(), e.m11(), e.m12(), e.posX(), e.posY(), e.scaleX(), e.scaleY(), e.scaleZ());
    return xy[2] < 0f || xy[0] > worldXSize || xy[3] < 0f || xy[1] > worldYSize;
  }

  private static float[] transformBoundsXY(Vector3[] bounds, Matrix4f m, Vector3 pos, Vector3 scale) {
    return transformBoundsXY(bounds, m.m11, m.m21, m.m31, m.m12, m.m22, m.m32, pos.x, pos.y, scale.x, scale.y, scale.z);
  }

  private static float[] transformBoundsXY(Vector3[] bounds, float m00, float m01, float m02, float m10, float m11, float m12,
      float posX, float posY, float scaleX, float scaleY, float scaleZ) {
    float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
    float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
    for (int i = 0; i < 8; i++) {
      float cx = bounds[i & 1].x * scaleX;
      float cy = bounds[(i >> 1) & 1].y * scaleY;
      float cz = bounds[(i >> 2) & 1].z * scaleZ;
      float x = cx * m00 + cy * m01 + cz * m02 + posX;
      float y = cx * m10 + cy * m11 + cz * m12 + posY;
      if (x < minX) minX = x;
      if (x > maxX) maxX = x;
      if (y < minY) minY = y;
      if (y > maxY) maxY = y;
    }
    return new float[] { minX, minY, maxX, maxY };
  }

  private static Vector3[] computeBounds(List<MeshData> meshes) {
    float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
    float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
    for (MeshData mesh : meshes) {
      for (Vector3 v : mesh.vertices) {
        if (v.x < minX) minX = v.x;
        if (v.y < minY) minY = v.y;
        if (v.z < minZ) minZ = v.z;
        if (v.x > maxX) maxX = v.x;
        if (v.y > maxY) maxY = v.y;
        if (v.z > maxZ) maxZ = v.z;
      }
    }
    if (minX > maxX || minY > maxY || minZ > maxZ)
      return null;
    return new Vector3[] { new Vector3(minX, minY, minZ), new Vector3(maxX, maxY, maxZ) };
  }

  private record GeoEntry(float posX, float posY, float posZ, float m00, float m01, float m02, float m10, float m11, float m12, float m20, float m21,
                          float m22, float scaleX, float scaleY, float scaleZ, byte typeId, short id, byte extra) {

    GeoEntry(float posX, float posY, float posZ, Matrix4f m, float scaleX, float scaleY, float scaleZ, byte typeId, short id, byte extra) {
      this(posX, posY, posZ, m.m11, m.m21, m.m31, m.m12, m.m22, m.m32, m.m13, m.m23, m.m33, scaleX, scaleY, scaleZ, typeId, id, extra);
    }
  }

  private record TerrainKey<T>(int xSize, int ySize, T data) {}

  @FunctionalInterface
  interface ThrowingConsumer<T> {
    void consume(T buffer) throws Exception;
  }
}
