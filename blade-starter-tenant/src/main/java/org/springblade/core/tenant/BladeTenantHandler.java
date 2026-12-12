/**
 * Copyright (c) 2018-2099, Chill Zhuang 庄骞 (bladejava@qq.com).
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.springblade.core.tenant;

import com.baomidou.mybatisplus.core.metadata.TableFieldInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import org.springblade.core.tenant.mp.TenantEntity;
import org.springblade.core.tool.utils.Func;
import org.springblade.core.tool.utils.StringUtil;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 租户信息处理器（增强版：支持自动匹配租户表、全局共享表排除、前缀自动纳入）
 *
 * @author Chill
 */
@Slf4j
public class BladeTenantHandler implements TenantLineHandler, SmartInitializingSingleton {

	private final BladeTenantProperties properties;

	public BladeTenantHandler(BladeTenantProperties properties) {
		this.properties = properties;
	}

	/**
	 * 自动匹配的租户表名集合（小写），由 BladeTenantTableScanner 在启动后填充
	 */
	static final Set<String> AUTO_TABLES = ConcurrentHashMap.newKeySet();
	private static volatile boolean scanned = false;
	/** 控制日志打印频率，避免刷屏 */
	private int logCounter = 0;
	private static final int LOG_LIMIT = 20;

	@Override
	public Expression getTenantId() {
		return new StringValue(Func.toStr(TenantUtil.getTenantId(), properties.getDefaultTenantId()));
	}

	@Override
	public String getTenantIdColumn() {
		return properties.getColumn();
	}

	@Override
	public boolean ignoreTable(String tableName) {
		logCounter++;
		boolean verbose = logCounter <= LOG_LIMIT;

		if (verbose) {
			log.info("[BladeTenant#{}] ignoreTable({}) called", logCounter, tableName);
		}

		if (BladeTenantHolder.isIgnore()) {
			if (verbose) {
				log.info("[BladeTenant#{}] → IGNORED: BladeTenantHolder.isIgnore()=true", logCounter);
			}
			return true;
		}
		if (TenantUtil.isIgnore()) {
			if (verbose) {
				log.info("[BladeTenant#{}] → IGNORED: TenantUtil.isIgnore()=true", logCounter);
			}
			return true;
		}

		// 超级管理员（租户000000且角色包含admin）忽略租户隔离
		if (AdminTenantUtil.isSuperAdmin()) {
			if (verbose) {
				log.info("[BladeTenant#{}] → IGNORED: Super admin detected", logCounter);
			}
			return true;
		}

		String tenantId = TenantUtil.getTenantId();
		if (StringUtil.isBlank(tenantId)) {
			if (verbose) {
				log.info("[BladeTenant#{}] → IGNORED: tenantId is blank/null! (value='{}')", logCounter, tenantId);
			}
			return true;
		}

		String lowerName = tableName.toLowerCase();

		// 0. 排除表（最高优先级 — 全局共享表，不参与租户过滤）
		if (properties.getExcludeTables() != null
			&& properties.getExcludeTables().stream().anyMatch(item -> tableName.equalsIgnoreCase(item))) {
			log.info("[BladeTenant#{}] → EXCLUDED (global shared table): {}", logCounter, tableName);
			return true;
		}

		// 1. 手动配置检查
		boolean manualMatch = containsIgnoreCase(properties.getTables(), tableName)
			|| containsIgnoreCase(properties.getBladeTables(), tableName);
		if (manualMatch) {
			log.info("[BladeTenant#{}] → TENANT TABLE (manual config): {}", logCounter, tableName);
			return false;
		}

		// 2. 自动扫描（懒加载 + 缓存，含 v5.1 autoPrefixes 扫描结果）
		boolean autoMatch = isAutoTenantTable(lowerName);
		if (verbose) {
			log.info("[BladeTenant#{}] → autoMatch={} for table '{}', scanned={}, cacheSize={}",
				logCounter, autoMatch, tableName, scanned, AUTO_TABLES.size());
		}
		return !autoMatch;
	}

	private static boolean containsIgnoreCase(Iterable<String> values, String target) {
		if (values == null || target == null) {
			return false;
		}
		for (String value : values) {
			if (target.equalsIgnoreCase(value)) {
				return true;
			}
		}
		return false;
	}

	private boolean isAutoTenantTable(String tableName) {
		if (AUTO_TABLES.contains(tableName)) {
			return true;
		}
		if (!scanned) {
			synchronized (BladeTenantHandler.class) {
				if (!scanned) {
					scanFromTableInfoHelper();
					scanned = true;
				}
			}
		}
		return findSingleTable(tableName);
	}

	/**
	 * 从 TableInfoHelper 已缓存的 TableInfo 中收集所有 TenantEntity 子类表名
	 * （由 BladeTenantTableScanner.preloadAll() 先调用 getTableInfo 预热）
	 */
	static void scanFromTableInfoHelper() {
		try {
			var tableInfos = TableInfoHelper.getTableInfos();
			int totalCount = tableInfos.size();
			int count = 0;
			for (var info : tableInfos) {
				Class<?> entityClass = info.getEntityType();
				if (entityClass != null && TenantEntity.class.isAssignableFrom(entityClass)) {
					String name = info.getTableName();
					if (name != null && !name.isEmpty()) {
						AUTO_TABLES.add(name.toLowerCase());
						count++;
						log.info("[BladeTenant] SCAN-HIT: {} -> extends TenantEntity ({})", name, entityClass.getName());
					}
				} else if (entityClass != null && count + 1 <= LOG_LIMIT) {
					log.info("[BladeTenant] SCAN-SKIP: {} -> class={} (NOT TenantEntity)",
						info.getTableName(), entityClass.getName());
				}
			}
			log.info("[BladeTenant] === SCAN COMPLETE: total entities={}, tenant tables registered={} ===",
				totalCount, count);
		} catch (Exception e) {
			log.warn("[BladeTenant] Failed to scan: {}", e.getMessage(), e);
		}
	}

	private boolean findSingleTable(String tableName) {
		try {
			for (var info : TableInfoHelper.getTableInfos()) {
				if (tableName.equalsIgnoreCase(info.getTableName())) {
					Class<?> entityClass = info.getEntityType();
					log.info("[BladeTenant] SINGLE-LOOKUP: table={}, entity={}, isTenantEntity={}",
						tableName,
						entityClass != null ? entityClass.getName() : "null",
						entityClass != null && TenantEntity.class.isAssignableFrom(entityClass));
					if (entityClass != null && TenantEntity.class.isAssignableFrom(entityClass)) {
						AUTO_TABLES.add(tableName.toLowerCase());
						return true;
					}
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	/**
	 * v5.1 新增：按前缀自动纳入租户表。
	 *
	 * <p>本地增强的 TenantEntity 自动扫描仍保留；这里额外按 autoPrefixes 扫描实体字段，
	 * 只要表名匹配前缀且实体包含租户字段，就纳入租户表集合。</p>
	 */
	@Override
	public void afterSingletonsInstantiated() {
		scanFromTableInfoHelper();
		scanned = true;

		if (properties.getAutoPrefixes() == null || properties.getAutoPrefixes().isEmpty()) {
			return;
		}
		for (TableInfo tableInfo : TableInfoHelper.getTableInfos()) {
			String tableName = tableInfo.getTableName();
			if (StringUtil.isBlank(tableName)) {
				continue;
			}
			boolean prefixMatch = properties.getAutoPrefixes().stream()
				.anyMatch(prefix -> StringUtil.isNotBlank(prefix) && tableName.toLowerCase().startsWith(prefix.toLowerCase()));
			if (!prefixMatch) {
				continue;
			}
			boolean hasTenantColumn = tableInfo.getFieldList() != null
				&& tableInfo.getFieldList().stream()
				.map(TableFieldInfo::getColumn)
				.anyMatch(column -> properties.getColumn().equals(column));
			if (hasTenantColumn) {
				AUTO_TABLES.add(tableName.toLowerCase());
			}
		}
	}
}
