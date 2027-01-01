package com.github.kittinunf.fuel.json

import org.json.JSONArray
import org.json.JSONObject

/** 源的接口里用到的一个小类型：还没有解析的 JSON */
class FuelJson(val content: String) {
    fun obj(): JSONObject = JSONObject(content)
    fun array(): JSONArray = JSONArray(content)
}
