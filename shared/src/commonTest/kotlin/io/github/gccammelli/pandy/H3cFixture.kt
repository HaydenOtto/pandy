package io.github.gccammelli.pandy

import kotlinx.serialization.json.*

/** Synthetic report. The physical tool address stays put when its live id changes to zero. */
internal fun h3cStatus(): JsonObject = json.parseToJsonElement("""
    {"print":{"command":"push_status","msg":0,"gcode_state":"RUNNING","nozzle_temper":39,"nozzle_target_temper":0,
      "ams":{"tray_now":"3","ams":[{"id":"32","zone_info":[
        {"zone_id":0,"zone_slots":[5,7],"humidity_raw":"47","temp":"35.2","dry_time":0},
        {"zone_id":1,"zone_slots":[0,1,2,3,4,6,8],"humidity_raw":"40","temp":"37.8","dry_time":0}],
        "tray":[{"id":"0","state":256},
          {"id":"1","tray_type":"PETG","tray_color":"037EB9FF"},
          {"id":"2","tray_type":"PLA","tray_color":"F6F6F6FF"},
          {"id":"3","tray_type":"PLA","tray_sub_brands":"PLA Matte","tray_color":"191919FF","remain":84},
          {"id":"4","tray_type":"PLA","tray_color":"5ACF80FF"},
          {"id":"5","tray_type":"Support","tray_sub_brands":"Support W","tray_color":"DDDDDDFF"},
          {"id":"6","tray_type":"PLA","tray_color":"EC575AFF"},
          {"id":"7","tray_type":"TPU","tray_color":"252525FF"},
          {"id":"8","tray_type":"PLA","tray_color":"FFD141FF"}]}]},
      "vir_slot":[{"id":"247"},{"id":"248"},{"id":"249"},{"id":"250"},{"id":"251"},{"id":"252"},{"id":"253"},{"id":"254"},{"id":"255"}],
      "device":{"ctc":{"info":{"temp":36}},"nozzle":{"src_id":19,"info":[
        {"id":16,"addr_id":0,"temp":35,"diameter":0.4,"type":"HS01","snow":65535},
        {"id":17,"addr_id":1,"temp":36,"diameter":0.4,"type":"HS01","snow":8193},
        {"id":18,"addr_id":2,"temp":37,"diameter":0.4,"type":"HS01","snow":8194},
        {"id":0,"addr_id":3,"diameter":0.4,"type":"HS01","snow":8195,"temp":14418140},
        {"id":20,"addr_id":4,"temp":39,"diameter":0.4,"type":"HS01","snow":8196},
        {"id":21,"addr_id":5,"temp":40,"diameter":0.4,"type":"HS01","snow":8197},
        {"id":22,"addr_id":6,"temp":41,"diameter":0.4,"type":"HS01","snow":8198},
        {"id":23,"addr_id":7,"temp":42,"diameter":0.4,"type":"HT01","snow":63488},
        {"id":24,"addr_id":8,"temp":43,"diameter":0.6,"type":"HS01","snow":8200}]}}}}
""").jsonObject

internal fun h3cPrinter(status: JsonObject = h3cStatus()): Printer {
    val config = LanConfig("192.0.2.5", "32XTEST00000000", "", "H3C")
    val rows = lanEntities(config, status, true)
    val devices = buildJsonArray {
        for (device in rows.map { it.first.device }.distinct()) addJsonObject {
            put("id", device)
            put("model", when { device == "printer" -> "H3C"; device.startsWith("ams") -> rows.first { it.first.device == device }.first.deviceModel; else -> "External Spool" })
            if (device != "printer") put("via_device_id", "printer")
            putJsonArray("identifiers") { addJsonArray { add("bambu_lab"); add("TEST_$device") } }
        }
    }
    val entities = buildJsonArray {
        for ((row, _) in rows) addJsonObject {
            put("entity_id", row.id); put("device_id", row.device); put("platform", "bambu_lab")
            put("translation_key", row.key); put("unique_id", "TEST_${row.uid}")
        }
    }
    return Printer(printersFrom(devices, entities).single(), rows.associate { it.second.id to it.second })
}
