# B+ Tree Implementation

A complete B+ tree data structure implementation in Java with disk persistence, demonstrating systems-level programming and database index internals.

## Overview

This project implements a B+ tree from scratch - the fundamental data structure powering database indexes in systems like PostgreSQL, MySQL, and SQLite. It includes node serialization, tree traversal, insertion with splitting, and a custom iterator with advanced querying capabilities.

## Features

### Core B+ Tree Operations
- **Insert:** With automatic node splitting and tree rebalancing
- **Get:** Efficient key lookup with O(log n) complexity
- **Remove:** Key deletion (simplified without rebalancing)
- **Bulk Load:** Optimized batch insertion for initial data loading

### Node Management
- **Leaf Nodes:** Store actual data records with sibling pointers
- **Inner Nodes:** Store keys and child pointers for navigation
- **Serialization:** Custom binary format for disk persistence

### Advanced Iterator
- **Range Queries:** Support for lower/upper bound filtering
- **LIMIT Support:** Efficient result set limiting
- **Custom Predicates:** Arbitrary filtering functions

## Architecture

```
┌─────────────────────────────────────────┐
│              BPlusTree                  │
│  ┌─────────────────────────────────┐   │
│  │         InnerNode               │   │
│  │    [keys | child pointers]      │   │
│  └─────────────────────────────────┘   │
│           /        \                    │
│  ┌────────┐      ┌────────┐           │
│  │LeafNode│ ──►  │LeafNode│ ──► ...   │
│  │[k,v]   │      │[k,v]   │           │
│  └────────┘      └────────┘           │
└─────────────────────────────────────────┘
```

## Technical Details

### Persistence Layer
- Page-based storage with LRU caching
- Binary serialization for nodes
- Automatic page allocation and management

### Type System
- Generic DataBox types (Int, String, Float, etc.)
- Schema support for complex records
- RecordId-based record identification

## Tech Stack

- **Language:** Java 17
- **Build:** Maven
- **Testing:** JUnit with 42+ test cases
- **Concepts:** Data structures, File I/O, Serialization

## Project Structure

```
bplus-tree/
├── src/main/java/
│   ├── index/
│   │   ├── BPlusTree.java      # Main tree implementation
│   │   ├── BPlusNode.java      # Abstract node class
│   │   ├── LeafNode.java       # Leaf node implementation
│   │   └── InnerNode.java      # Inner node implementation
│   ├── databox/                # Type system
│   ├── io/                     # Page I/O and caching
│   └── table/                  # Record management
└── src/test/java/              # Comprehensive test suite
```

## Code Statistics

- ~10,000 lines of Java code
- 66 classes
- 42+ unit tests

## Usage

```bash
# Build
mvn compile

# Run tests
mvn test

# Run specific test
mvn test -Dtest=TestBPlusNode#testFromBytes
```

## Skills Demonstrated

- Systems programming in Java
- Data structure implementation
- Disk I/O and caching strategies
- Binary serialization/deserialization
- Iterator design patterns
- Database internals understanding
