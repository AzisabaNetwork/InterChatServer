@file:Suppress("ExposedReference")

package net.azisaba.interchatserver.schemas

import net.azisaba.interchatserver.DatabaseHolder
import net.azisaba.interchatserver.util.MemoizeFunctions
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.dao.Entity
import org.jetbrains.exposed.v1.dao.EntityClass
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID

object SchemaLuckPerms {
    object PlayersTable : IdTable<String>("luckperms_players") {
        override val id = varchar("uuid", 36).entityId()
        val username = varchar("username", 16).uniqueIndex()
        val primaryGroup = varchar("primary_group", 36)
    }

    class Players(id: EntityID<String>) : Entity<String>(id) {
        companion object : EntityClass<String, Players>(PlayersTable) {
            val getUsernameById: (id: UUID) -> String? = MemoizeFunctions.memoize(1000 * 60 * 10) { id -> // 10 minutes
                transaction(DatabaseHolder.luckPerms) {
                    findById(id.toString())?.username
                }
            }
        }

        val username by PlayersTable.username
        val primaryGroup by PlayersTable.primaryGroup
    }

    object UserPermissionsTable : IntIdTable("luckperms_user_permissions") {
        val uuid = varchar("uuid", 36)
        val permission = varchar("permission", 200)
        val value = bool("value")
        val server = varchar("server", 36)
        val world = varchar("world", 36)
        val expiry = long("expiry")
        val contexts = varchar("contexts", 200)
    }

    class UserPermissions(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<UserPermissions>(UserPermissionsTable) {
            val getGroupsForPlayer: (uuid: UUID) -> List<UserPermissions> = MemoizeFunctions.memoize(1000 * 30) { uuid -> // 30 seconds
                transaction(DatabaseHolder.luckPerms) {
                    find {
                        (UserPermissionsTable.uuid eq uuid.toString()) and
                                (UserPermissionsTable.permission like "group.%") and
                                (UserPermissionsTable.value eq true)
                    }
                        .sortedByDescending { GroupPermissions.getGroupWeight(it.permission.removePrefix("group.")) }
                        .toList()
                }
            }

            fun hasAnyGroup(uuid: UUID, vararg groups: String, server: String = "global"): Boolean =
                getGroupsForPlayer(uuid).any {
                    it.server == server &&
                            it.world == "global" &&
                            groups.contains(it.permission.removePrefix("group."))
                }

            val getPermissions = MemoizeFunctions.memoize<UUID, List<UserPermissions>>(1000 * 60) {
                transaction(DatabaseHolder.luckPerms) {
                    find { UserPermissionsTable.uuid eq it.toString() }.toList()
                }
            }

            fun getPurchasedProductIds(uuid: UUID): Set<Long> = transaction(DatabaseHolder.luckPerms) {
                val prefix = "azisaba.store."
                find {
                    (UserPermissionsTable.uuid eq uuid.toString()) and
                            (UserPermissionsTable.permission like "$prefix%") and
                            (UserPermissionsTable.value eq true) and
                            (UserPermissionsTable.server eq "global") and
                            (UserPermissionsTable.world eq "global") and
                            (UserPermissionsTable.contexts eq "{}") and
                            (UserPermissionsTable.expiry eq 0L)
                }.mapNotNull { it.permission.substringAfter(prefix).toLongOrNull() }.toSet()
            }

            fun setPermission(uuid: UUID, node: String, value: Boolean, server: String = "global", world: String = "global", expiry: Long = 0, contexts: String = "{}") {
                transaction(DatabaseHolder.luckPerms) {
                    UserPermissionsTable.deleteWhere {
                        UserPermissionsTable.uuid eq uuid.toString() and
                                (UserPermissionsTable.permission eq node) and
                                (UserPermissionsTable.server eq server) and
                                (UserPermissionsTable.world eq world) and
                                (UserPermissionsTable.contexts eq contexts)
                    }
                    UserPermissionsTable.insert {
                        it[UserPermissionsTable.uuid] = uuid.toString()
                        it[UserPermissionsTable.permission] = node
                        it[UserPermissionsTable.value] = value
                        it[UserPermissionsTable.server] = server
                        it[UserPermissionsTable.world] = world
                        it[UserPermissionsTable.expiry] = expiry
                        it[UserPermissionsTable.contexts] = contexts
                    }
                }
            }
        }

        val uuid by UserPermissionsTable.uuid
        val permission by UserPermissionsTable.permission
        val value by UserPermissionsTable.value
        val server by UserPermissionsTable.server
        val world by UserPermissionsTable.world
        val expiry by UserPermissionsTable.expiry
        val contexts by UserPermissionsTable.contexts
    }

    object GroupPermissionsTable : IntIdTable("luckperms_group_permissions") {
        val name = varchar("name", 36)
        val permission = varchar("permission", 200)
        val value = bool("value")
        val server = varchar("server", 36)
        val world = varchar("world", 36)
        val expiry = integer("expiry")
        val contexts = varchar("contexts", 200)
    }

    class GroupPermissions(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<GroupPermissions>(GroupPermissionsTable) {
            val getGroupWeight: (name: String) -> Long = MemoizeFunctions.memoize(1000 * 60 * 60 * 2) { // 2 hours
                transaction(DatabaseHolder.luckPerms) {
                    find {
                        (GroupPermissionsTable.name eq it) and
                                (GroupPermissionsTable.permission like "weight.%") and
                                (GroupPermissionsTable.value eq true)
                    }
                        .limit(1)
                        .firstOrNull()
                        ?.permission
                        ?.removePrefix("weight.")
                        ?.toLong()
                        ?: 0
                }
            }

            val getPermissions = MemoizeFunctions.memoize<String, List<GroupPermissions>>(1000 * 60) {
                transaction(DatabaseHolder.luckPerms) {
                    find { GroupPermissionsTable.name eq it }.toList()
                }
            }
        }

        val name by GroupPermissionsTable.name
        val permission by GroupPermissionsTable.permission
        val value by GroupPermissionsTable.value
        val server by GroupPermissionsTable.server
        val world by GroupPermissionsTable.world
        val expiry by GroupPermissionsTable.expiry
        val contexts by GroupPermissionsTable.contexts
    }
}
