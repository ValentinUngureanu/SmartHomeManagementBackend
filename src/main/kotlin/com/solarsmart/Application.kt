package com.solarsmart

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.http.*
import io.ktor.server.request.*
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.*
import kotlin.random.Random

fun main() {
    val dbUrl = "jdbc:mysql://localhost:3306/solarsmart?useSSL=false&serverTimezone=UTC&createDatabaseIfNotExist=true"
    val dbUser = "root"
    val dbPassword = "admin1234"
    
    Database.connect(dbUrl, driver = "com.mysql.cj.jdbc.Driver", user = dbUser, password = dbPassword)

    transaction {
        SchemaUtils.create(Users, Devices, SolarDataPoints, AutomationRules, MaintenanceLogs)
        seedInitialData()
    }

    embeddedServer(Netty, port = 3000, host = "0.0.0.0", module = Application::module)
        .start(wait = true)
}

fun Application.module() {
    install(ContentNegotiation) {
        json()
    }
    install(CORS) {
        anyHost()
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.respondText(text = "500: $cause", status = HttpStatusCode.InternalServerError)
        }
    }

    routing {
        get("/") { call.respondRedirect("/swagger") }
        swaggerUI(path = "swagger", swaggerFile = "openapi/documentation.yaml")
        authRoutes()
        deviceRoutes()
        solarRoutes()
        automationRoutes()
        maintenanceRoutes()
    }
}

// --- Database Schema ---

object Users : Table("users") {
    val id = varchar("id", 50)
    val username = varchar("username", 50)
    val email = varchar("email", 100)
    val password = varchar("password", 50)
    val role = varchar("role", 20)
    override val primaryKey = PrimaryKey(id)
}

object Devices : Table("devices") {
    val id = varchar("id", 50)
    val name = varchar("name", 100)
    val type = varchar("type", 50)
    val status = varchar("status", 20)
    val consumption = double("consumption")
    val isEcoModeEnabled = bool("is_eco_mode")
    val schedule = varchar("schedule", 100).nullable()
    override val primaryKey = PrimaryKey(id)
}

object AutomationRules : Table("automation_rules") {
    val id = varchar("id", 50)
    val trigger = varchar("rule_trigger", 255)
    val action = varchar("rule_action", 255)
    val isActive = bool("is_active")
    override val primaryKey = PrimaryKey(id)
}

object MaintenanceLogs : Table("maintenance_logs") {
    val id = integer("id").autoIncrement()
    val systemType = varchar("system_type", 50) // SOLAR or BATTERY
    val scheduledTimestamp = long("scheduled_timestamp")
    override val primaryKey = PrimaryKey(id)
}

object SolarDataPoints : Table("solar_data") {
    val timestamp = long("timestamp")
    val pvProduction = double("pv_production")
    val batteryLevel = integer("battery_level")
    val batteryStatus = varchar("battery_status", 20)
    val houseConsumption = double("house_consumption")
    val gridExport = double("grid_export")
    val gridImport = double("grid_import")
}

// --- Data Models ---

@Serializable
data class User(val id: String, val username: String, val email: String, val role: String, val password: String? = null)

@Serializable
data class IoTDevice(val id: String, val name: String, val type: String, var status: String, var consumption: Double, var isEcoModeEnabled: Boolean, val schedule: String? = null)

@Serializable
data class SolarData(val timestamp: Long, val pvProduction: Double, val batteryLevel: Int, val batteryStatus: String, val houseConsumption: Double, val gridExport: Double, val gridImport: Double)

@Serializable
data class AutomationRule(val id: String, val trigger: String, val action: String, val isActive: Boolean)

@Serializable
data class MaintenanceInfo(val systemType: String, val timestamp: Long?)

@Serializable
data class LoginRequest(val identifier: String, val password: String)

@Serializable
data class RegisterRequest(val username: String, val email: String, val password: String)

@Serializable
data class UpdateProfileRequest(val username: String, val email: String, val password: String? = null)

// --- Routes ---

fun Route.authRoutes() {
    route("/api/auth") {
        post("/login") {
            val req = call.receive<LoginRequest>()
            val user = transaction {
                Users.selectAll().where { (Users.username eq req.identifier) or (Users.email eq req.identifier) }
                    .andWhere { Users.password eq req.password }
                    .map { User(it[Users.id], it[Users.username], it[Users.email], it[Users.role]) }
                    .singleOrNull()
            }
            if (user != null) call.respond(user) else call.respond(HttpStatusCode.Unauthorized)
        }

        post("/register") {
            val req = call.receive<RegisterRequest>()
            transaction {
                Users.insert {
                    it[id] = UUID.randomUUID().toString()
                    it[username] = req.username
                    it[email] = req.email
                    it[password] = req.password
                    it[role] = "USER"
                }
            }
            call.respond(HttpStatusCode.Created)
        }

        put("/profile/{id}") {
            val userId = call.parameters["id"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val req = call.receive<UpdateProfileRequest>()
            transaction {
                Users.update({ Users.id eq userId }) {
                    it[username] = req.username
                    it[email] = req.email
                    if (req.password != null) it[password] = req.password
                }
            }
            call.respond(HttpStatusCode.OK)
        }
    }
}

fun Route.deviceRoutes() {
    route("/api/devices") {
        get {
            val devs = transaction { Devices.selectAll().map { IoTDevice(it[Devices.id], it[Devices.name], it[Devices.type], it[Devices.status], it[Devices.consumption], it[Devices.isEcoModeEnabled], it[Devices.schedule]) } }
            call.respond(devs)
        }
        post("/{id}/toggle") {
            val id = call.parameters["id"]!!
            transaction {
                val row = Devices.selectAll().where { Devices.id eq id }.single()
                val nextStatus = if (row[Devices.status] == "ONLINE") "STANDBY" else "ONLINE"
                Devices.update({ Devices.id eq id }) {
                    it[status] = nextStatus
                    it[consumption] = if (nextStatus == "ONLINE") 1.2 else 0.0
                }
            }
            call.respond(HttpStatusCode.OK)
        }
    }
}

fun Route.automationRoutes() {
    route("/api/automations") {
        get {
            val rules = transaction { AutomationRules.selectAll().map { AutomationRule(it[AutomationRules.id], it[AutomationRules.trigger], it[AutomationRules.action], it[AutomationRules.isActive]) } }
            call.respond(rules)
        }
        post {
            val req = call.receive<AutomationRule>()
            transaction {
                AutomationRules.insert {
                    it[id] = UUID.randomUUID().toString()
                    it[trigger] = req.trigger
                    it[action] = req.action
                    it[isActive] = true
                }
            }
            call.respond(HttpStatusCode.Created)
        }
        post("/{id}/toggle") {
            val id = call.parameters["id"]!!
            val active = call.receive<Boolean>()
            transaction { AutomationRules.update({ AutomationRules.id eq id }) { it[isActive] = active } }
            call.respond(HttpStatusCode.OK)
        }
    }
}

fun Route.maintenanceRoutes() {
    route("/api/maintenance") {
        get("/{type}") {
            val type = call.parameters["type"]!!
            val log = transaction { 
                MaintenanceLogs.selectAll().where { MaintenanceLogs.systemType eq type }
                    .orderBy(MaintenanceLogs.id, SortOrder.DESC).limit(1)
                    .map { it[MaintenanceLogs.scheduledTimestamp] }.singleOrNull()
            }
            call.respond(MaintenanceInfo(type, log))
        }
        post {
            val req = call.receive<MaintenanceInfo>()
            transaction {
                MaintenanceLogs.deleteWhere { MaintenanceLogs.systemType eq req.systemType }
                if (req.timestamp != null) {
                    MaintenanceLogs.insert {
                        it[systemType] = req.systemType
                        it[scheduledTimestamp] = req.timestamp
                    }
                }
            }
            call.respond(HttpStatusCode.OK)
        }
    }
}

fun Route.solarRoutes() {
    get("/api/solar/current") {
        call.respond(SolarData(System.currentTimeMillis(), 5.2 + Random.nextDouble(-1.0, 1.0), 82, "CHARGING", 2.4, 2.8, 0.0))
    }
}

fun seedInitialData() {
    if (Users.selectAll().count() == 0L) {
        Users.insert { it[id] = "admin_id"; it[username] = "admin"; it[password] = "admin"; it[email] = "admin@solarsmart.com"; it[role] = "ADMIN" }
    }
    if (Devices.selectAll().count() == 0L) {
        val initialDevices = listOf(
            IoTDevice("1", "Water Heater", "WATER_HEATER", "ONLINE", 1.5, true, "08:00 - 10:00"),
            IoTDevice("2", "Living Room AC", "HVAC", "ONLINE", 2.2, false),
            IoTDevice("3", "Heat Pump", "OTHER", "STANDBY", 0.5, true, "Nightly"),
            IoTDevice("5", "EV Charger", "EV_CHARGER", "ONLINE", 7.4, false, "Priority")
        )
        initialDevices.forEach { dev ->
            Devices.insert { it[id] = dev.id; it[name] = dev.name; it[type] = dev.type; it[status] = dev.status; it[consumption] = dev.consumption; it[isEcoModeEnabled] = dev.isEcoModeEnabled; it[schedule] = dev.schedule }
        }
    }
}
