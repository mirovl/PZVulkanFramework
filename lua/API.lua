-- SPDX-License-Identifier: GPL-3.0-only
require "PZAPI/ModOptions"
require "PZVK/FrameRate"

PZVK = PZVK or {}
PZVK.apiVersion = 3

local effects = {}

-- Always ship English Mod Options labels. B42 Translate encoding is unreliable for
-- non-ASCII (mojibake under RU/other codepages), and getText can return garbled text
-- that still looks "resolved" — so never prefer non-ASCII game strings here.
local FALLBACK = {
    UI_PZVK_Title = "Vulkan shaders",
    UI_PZVK_ModelPixels = "Pixelated 3D models",
    UI_PZVK_ModelPixelsDescription = "Nearest texels on Vulkan models (closer to older close-up look). Mild 2x2 grid only for small distant footprints. Keeps background, alpha and depth. On by default.",
    UI_PZVK_Master = "Enable shader effects",
    UI_PZVK_Explanation = "One visual overhaul can run with multiple regular effects. Effects apply to the world before the interface. Up to 8 effects at once. No effect is enabled by default.",
    UI_PZVK_Overhaul = "Visual overhaul (one at a time)",
    UI_PZVK_Effect = "Stackable effect",
    UI_PZVK_Enable = "Enable",
    UI_PZVK_Diagnostics = "Shader status and errors",
}
local function isAscii(text)
    if text == nil then return false end
    return not tostring(text):find("[\128-\255]")
end
local function T(key)
    local text = getText and getText(key) or nil
    -- Prefer English FALLBACK whenever Translate looks unresolved or non-ASCII (mojibake).
    if text ~= nil and text ~= "" and text ~= key and isAscii(text) then return text end
    return FALLBACK[key] or key
end

local options = PZAPI.ModOptions:create("PZVKShaders", T("UI_PZVK_Title"))
local stored = {}
local reader = getFileReader("ModOptions.ini", false)
if reader then
    while true do
        local line = reader:readLine()
        if not line then break end
        local kind, owner, id, value = line:match("^([^|]+)|([^|]+)|([^|]+)|(.+)$")
        if owner == "PZVKShaders" then stored[id] = {kind = kind, value = value} end
    end
    reader:close()
end

local function native(operation, args)
    if not PZVKNative then return nil, "PZ Vulkan Framework Java backend is not loaded" end
    local ok, result = PZVKNative.call(operation, args)
    if not ok then return nil, result end
    return result
end

local function restore(option)
    local saved = stored[option.id]
    if saved then
        if saved.kind == "tickbox" then option:setValue(saved.value == "true") end
        if saved.kind == "combobox" then
            local value = tonumber(saved.value)
            if value and value == math.floor(value) and value >= 1 and value <= #option.values then option:setValue(value) end
        end
        if saved.kind == "slider" then
            local value = tonumber(saved.value)
            if value and value == value then option:setValue(math.max(option.min, math.min(option.max, value))) end
        end
    end
end

options:addDescription("Uncapped FPS is available in the game's Display settings under Frame rate. Select it there to remove the game FPS limit. VSync and driver limits still apply. Your current limit is unchanged.")

local ownedChunks = options:addTickBox("ownedChunks", "Vulkan chunk producer (experimental, restart required)", false)
restore(ownedChunks)
options:addDescription("Builds supported chunk caches directly in Vulkan. The scene still uses a GPU adapter. Windows only; disabled by default because an FPS improvement is not yet established. Apply, then fully restart the game. Turning this off restores the previous tile renderer after restart.")
local chunkScene = options:addTickBox("chunkScene", "Direct Vulkan chunk scene (experimental, restart required)", false)
restore(chunkScene)
options:addDescription("Requires Vulkan chunk producer. Reads resident chunk images directly in Vulkan. Can lower FPS while native passes still require scene transfers. Off by default; existing producer settings are unchanged. Apply, then fully restart the game.")

local chunkCache = options:addComboBox("chunkCache", "Chunk cache memory (restart required)")
for index, name in ipairs({"Auto", "128 MiB", "256 MiB", "512 MiB"}) do chunkCache:addItem(name, index == 1) end
restore(chunkCache)
options:addDescription("Auto uses a bounded share of video memory for resident Vulkan chunks. Larger caches can reduce eviction during movement. Apply and fully restart the game.")

local modelCache = options:addComboBox("modelCache", "Model render cache memory (restart required)")
for index, name in ipairs({"Auto", "128 MiB", "256 MiB", "512 MiB"}) do modelCache:addItem(name, index == 1) end
restore(modelCache)
options:addDescription("Auto gives model render targets a bounded share of video memory. Helps prevent repeated allocations when large models and smaller targets are visible together. Apply and fully restart the game.")

local actorMaterials = options:addTickBox("actorMaterials", "Vulkan actor appearance (test, restart required)", true)
restore(actorMaterials)
options:addDescription("Builds supported character and zombie skin/clothing textures in Vulkan. On by default on Windows in this test build. Geometry, vehicles and world composition keep their previous path. Apply and fully restart to enable or disable. No FPS improvement is promised.")

local upscaleQuality = options:addComboBox("fsrQuality", "FSR 1 quality")
local upscaleNames = {"off", "ultra_quality", "quality", "balanced", "performance"}
for index, name in ipairs({"Off (native)", "Ultra Quality (1.3x)", "Quality (1.5x)", "Balanced (1.7x)", "Performance (2x)"}) do
    upscaleQuality:addItem(name, index == 1)
end
restore(upscaleQuality)
local upscaleSharpness = options:addSlider("fsrSharpness", "FSR sharpness", 0, 100, 1, 20)
restore(upscaleSharpness)
options:addDescription("Reduces world resolution, then applies AMD FSR 1 before the full-resolution interface. Does not change camera zoom. Best when limited by the GPU; chunk preparation and custom post-effects keep their current cost. Off by default. Single-player viewport only.")

local pixelModels = options:addTickBox("modelPixels", T("UI_PZVK_ModelPixels"), true)
restore(pixelModels)
options:addDescription(T("UI_PZVK_ModelPixelsDescription"))

local master = options:addTickBox("master", T("UI_PZVK_Master"), true)
restore(master)
options:addDescription(T("UI_PZVK_Explanation"))
function PZVK.getCapabilities()
    return native("capabilities")
end

function PZVK.getDiagnostics()
    return native("diagnostics")
end

-- Four shader-visible resource slots (0..3). nil unbinds a slot.
function PZVK.bindResource(key, slot, handle)
    return native("bind", {key = key, slot = slot, handle = handle})
end

PZVK.vk = {}
function PZVK.vk.forMod(modId)
    if type(modId) ~= "string" or not modId:match("^[%w_.-]+$") or #modId > 96 then return nil, "Invalid modId" end
    local api = {}
    local function call(operation, definition, handle)
        if type(definition) ~= "table" then return nil, "Expected named arguments" end
        local args = {}
        for k, v in pairs(definition) do args[k] = v end
        args.modId = modId
        args.handle = handle
        return native(operation, args)
    end
    function api:createTexture(def) return call("vk.texture", def) end
    function api:updateTexture(handle, def) return call("vk.texture", def, handle) end
    function api:loadTexture(path) return call("vk.loadTexture", {path = path}) end
    function api:createBuffer(values) return call("vk.buffer", {values = values}) end
    function api:updateBuffer(handle, values) return call("vk.buffer", {values = values}, handle) end
    function api:createMesh(def) return call("vk.mesh", def) end
    function api:updateMesh(handle, def) return call("vk.mesh", def, handle) end
    function api:createMaterial(def) return call("vk.material", def) end
    function api:updateMaterial(handle, def) return call("vk.material", def, handle) end
    function api:createRenderTarget(def) return call("vk.target", def) end
    function api:createBatch(def) return call("vk.batch", def) end
    function api:updateBatch(handle, def) return call("vk.batch", def, handle) end
    function api:submit(target, drawsOrBatch, projection)
        if type(drawsOrBatch) == "string" then
            return call("vk.submit", {batch = drawsOrBatch}, target)
        end
        return call("vk.submit", {draws = drawsOrBatch, projection = projection}, target)
    end
    function api:clear(target) return self:submit(target, {}) end
    function api:destroy(handle) return call("vk.destroy", {}, handle) end
    function api:releaseAll() return call("vk.release", {}) end
    function api:getStatus(handle) return call("vk.status", {}, handle) end
    return api
end

function PZVK.getEffectStatus(key)
    return native("status", {key = key})
end

local function refreshEnabled()
    for key, entry in pairs(effects) do
        local status = PZVK.getEffectStatus(key)
        if status then entry.enabled:setValue(status.enabled) end
    end
end

function PZVK.setEnabled(key, enabled)
    local ok, err = native("enable", {key = key, enabled = enabled})
    refreshEnabled()
    return ok, err
end

function PZVK.setParameter(key, name, value)
    local ok, err = native("parameter", {key = key, name = name, value = value})
    local entry = effects[key]
    if ok and entry and entry.parameters[name] then
        local option = entry.parameters[name]
        option:setValue(math.max(option.min, math.min(option.max, value)))
    end
    return ok, err
end

function PZVK.setMasterEnabled(enabled)
    local ok, err = native("master", {enabled = enabled})
    if ok then master:setValue(enabled) end
    return ok, err
end

local function readShader(modId, path)
    if type(path) ~= "string" or path:find("..", 1, true) or path:find(":", 1, true) or path:sub(1, 1) == "/" or path:find("\\", 1, true) then
        return nil, "shader must be a relative mod path with forward slashes"
    end
    local opened, file = pcall(getModFileReader, modId, path, false)
    if not opened then return nil, "Cannot open shader: " .. tostring(file) end
    if not file then return nil, "Cannot open shader: " .. path end
    local lines, size = {}, 0
    while true do
        local line = file:readLine()
        if not line then break end
        size = size + #line + 1
        if size > 65536 then file:close(); return nil, "Shader exceeds 64 KiB" end
        lines[#lines + 1] = line
    end
    file:close()
    return table.concat(lines, "\n")
end

function PZVK.registerEffect(definition)
    if type(definition) ~= "table" then return nil, "registerEffect expects a table" end
    local def = {}
    for key, value in pairs(definition) do def[key] = value end
    if def.parameters ~= nil and type(def.parameters) ~= "table" then return nil, "parameters must be a list" end
    for _, p in ipairs(def.parameters or {}) do
        if type(p) ~= "table" then return nil, "Each parameter must be a table" end
        if p.name ~= nil and type(p.name) ~= "string" then return nil, "Parameter name must be text" end
        if type(p.min or 0) == "number" and type(p.max or 1) == "number" and (p.min or 0) >= (p.max or 1) then return nil, "Parameter min must be below max" end
        if p.step ~= nil and (type(p.step) ~= "number" or p.step ~= p.step or p.step <= 0 or p.step == math.huge) then
            return nil, "Parameter step must be a finite positive number"
        end
    end
    if def.passes ~= nil then
        if type(def.passes) ~= "table" or #def.passes < 1 or #def.passes > 4 then return nil, "passes must be a list of 1..4 entries" end
        local resolved = {}
        for i, pass in ipairs(def.passes) do
            if type(pass) ~= "table" then return nil, "Each pass must be a table" end
            local source = pass.source
            if pass.shader and not source then
                if type(def.modId) ~= "string" then return nil, "modId must be text" end
                local text, err = readShader(def.modId, pass.shader)
                if not text then return nil, err end
                source = text
            end
            if type(source) ~= "string" then return nil, "Pass " .. i .. " needs source or shader" end
            resolved[i] = {source = source}
        end
        def.passes = resolved
        def.source = nil
        def.shader = nil
    elseif def.shader and not def.source then
        if type(def.modId) ~= "string" then return nil, "modId must be text" end
        local text, err = readShader(def.modId, def.shader)
        if not text then return nil, err end
        def.source = text
    end
    local key, err = native("register", def)
    if not key then return nil, err end
    local firstRow = #options.data + 1
    options:addTitle(def.name or def.id)
    options:addDescription((def.category == "visual_overhaul" and T("UI_PZVK_Overhaul") or T("UI_PZVK_Effect")) .. " / " .. def.modId)
    local entry = {modId = def.modId, category = def.category or "effect", parameters = {}, rows = {}}
    entry.enabled = options:addTickBox(key .. ".enabled", T("UI_PZVK_Enable"), false)
    restore(entry.enabled)
    entry.enabled.onChangeApply = function(_, value)
        if value and entry.category == "visual_overhaul" then
            for otherKey, other in pairs(effects) do
                if otherKey ~= key and other.category == "visual_overhaul" then other.enabled:setValue(false) end
            end
        end
    end
    for _, p in ipairs(def.parameters or {}) do
        local option = options:addSlider(key .. "." .. p.id, p.name or p.id, p.min or 0, p.max or 1, p.step or 0.01, p.default or 0)
        restore(option)
        entry.parameters[p.id] = option
    end
    for i = firstRow, #options.data do entry.rows[options.data[i]] = true end
    effects[key] = entry
    for name, option in pairs(entry.parameters) do native("parameter", {key = key, name = name, value = option:getValue()}) end
    native("master", {enabled = master:getValue()})
    local ok, enableError = native("enable", {key = key, enabled = entry.enabled:getValue()})
    refreshEnabled()
    if not ok then print("[PZVK] " .. tostring(enableError)) end
    return key
end

function PZVK.unregisterEffect(key)
    local ok, err = native("unregister", {key = key})
    local entry = effects[key]
    if ok and entry then
        for i = #options.data, 1, -1 do
            local row = options.data[i]
            if entry.rows[row] then
                if row.id then options.dict[row.id] = nil end
                table.remove(options.data, i)
            end
        end
        effects[key] = nil
    end
    return ok, err
end

function PZVK.unregisterMod(modId)
    if type(modId) ~= "string" then return nil, "modId must be text" end
    local keys = {}
    for key, entry in pairs(effects) do if entry.modId == modId then keys[#keys + 1] = key end end
    for _, key in ipairs(keys) do
        local ok, err = PZVK.unregisterEffect(key)
        if not ok then return nil, err end
    end
    return native("unregisterMod", {modId = modId})
end

function PZVK.applySettings()
    native("upscaling", {quality = upscaleNames[upscaleQuality:getValue()] or "off", sharpness = upscaleSharpness:getValue() / 100})
    native("modelPixels", {enabled = pixelModels:getValue()})
    native("master", {enabled = master:getValue()})
    local keys, desired = {}, {}
    for key, entry in pairs(effects) do keys[#keys + 1] = key; desired[key] = entry.enabled:getValue() end
    table.sort(keys)
    -- Disable first so switching a full stack does not transiently exceed its budget.
    for _, key in ipairs(keys) do if not desired[key] then native("enable", {key = key, enabled = false}) end end
    for _, key in ipairs(keys) do
        local entry = effects[key]
        for name, option in pairs(entry.parameters) do native("parameter", {key = key, name = name, value = option:getValue()}) end
        if desired[key] then
            local ok, err = native("enable", {key = key, enabled = true})
            if not ok then print("[PZVK] " .. tostring(err)) end
        end
    end
    refreshEnabled()
end
options.apply = PZVK.applySettings

function PZVK.showDiagnostics()
    require "ISUI/ISModalDialog"
    local caps, error = PZVK.getCapabilities()
    local diag = PZVK.getDiagnostics()
    local lines = {caps and caps.status or error}
    if PZVKNative and PZVKNative.actorMaterialsStatus then lines[#lines + 1] = PZVKNative.actorMaterialsStatus() end
    if caps then
        lines[#lines + 1] = string.format("API %s | worldColor=%s worldDepth=%s history=%s multiPass=%s",
            tostring(caps.apiVersion), tostring(caps.worldColor), tostring(caps.worldDepth),
            tostring(caps.frameHistory), tostring(caps.multiPass))
    end
    if diag then
        if diag.upscaling then lines[#lines + 1] = diag.upscaling end
        lines[#lines + 1] = string.format("historyReady=%s | tiles shared %s B / %s | effects buffers %s",
            tostring(diag.historyReady), tostring(diag.tileSharedBytes), tostring(diag.tileSharedResults), tostring(diag.effectBuffers))
        if diag.detail then lines[#lines + 1] = diag.detail end
    end
    local keys = {}
    for key in pairs(effects) do keys[#keys + 1] = key end
    table.sort(keys)
    for _, key in ipairs(keys) do
        local state = PZVK.getEffectStatus(key)
        if state then
            local message = key .. ": " .. state.state .. (state.enabled and " [on]" or " [off]")
            if state.error ~= "" then message = message .. "\n" .. state.error end
            print("[PZVK] " .. message)
            lines[#lines + 1] = message
        end
    end
    local dialog = ISModalDialog:new(0, 0, 640, 360, table.concat(lines, "\n"), false, nil, nil)
    dialog:initialise(); dialog:addToUIManager(); dialog:setAlwaysOnTop(true)
end
options:addButton("diagnostics", T("UI_PZVK_Diagnostics"), nil, PZVK.showDiagnostics)
Events.OnGameStart.Add(PZVK.applySettings)
return PZVK
