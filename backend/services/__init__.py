#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
services —— v3.0 通用化重构后的业务服务层
==================================================================
本包按业务领域拆分后端逻辑，避免 main.py / queries.py 变成"上帝模块"。

模块划分（每个文件一个服务）：
    neo4j_schema.py  Neo4j label / index / constraint 的迁移与初始化
    topics.py        专题 CRUD：创建/查询/软删除/恢复/彻底删除 + 端口分配

与现有模块的关系：
    queries.py / qdrant.py —— v2.0 沿用的「图谱只读查询」，本服务层不重复造轮子
    main.py              —— 只挂路由，业务逻辑委托给 services/* 和 queries/*
==================================================================
"""