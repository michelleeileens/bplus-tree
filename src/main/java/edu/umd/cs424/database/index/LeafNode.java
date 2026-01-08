package edu.umd.cs424.database.index;

import java.nio.ByteBuffer;
import java.util.*;

import edu.umd.cs424.database.BaseTransaction;
import edu.umd.cs424.database.common.Buffer;
import edu.umd.cs424.database.common.Pair;
import edu.umd.cs424.database.databox.DataBox;
import edu.umd.cs424.database.databox.Type;
import edu.umd.cs424.database.io.Page;
import edu.umd.cs424.database.table.RecordId;

/**
 * A leaf of a B+ tree. Every leaf in a B+ tree of order d stores between d and
 * 2d (key, record id) pairs and a pointer to its right sibling (i.e. the page
 * number of its right sibling). Moreover, every leaf node is serialized and
 * persisted on a single page; see toBytes and fromBytes for details on how a
 * leaf is serialized. For example, here is an illustration of two order 2
 * leafs connected together:
 *
 *   leaf 1 (stored on some page)          leaf 2 (stored on some other page)
 *   +-------+-------+-------+-------+     +-------+-------+-------+-------+
 *   | k0:r0 | k1:r1 | k2:r2 |       | --> | k3:r3 | k4:r4 |       |       |
 *   +-------+-------+-------+-------+     +-------+-------+-------+-------+
 */
class LeafNode extends BPlusNode {
    // Metadatta about the B+ tree hat this node belongs to.
    private final BPlusTreeMetadata metadata;

    // The page on which this leaf is serialized.
    private final Page page;

    // The keys and record ids of this leaf. `keys` is always sorted in ascending
    // order. The record id at index i corresponds to the key at index i. For
    // example, the keys [a, b, c] and the rids [1, 2, 3] represent the pairing
    // [a:1, b:2, c:3].
    //
    // Note the following subtlety. keys and rids are in-memory caches of the
    // keys and record ids stored on disk. Thus, consider what happens when you
    // create two LeafNode objects that point to the same page:
    //
    //   BPlusTreeMetadata meta = ...;
    //   int pageNum = ...;
    //   Page page = allocator.fetchPage(pageNum);
    //   ByteBuffer buf = page.getByteBuffer();
    //
    //   LeafNode leaf0 = LeafNode.fromBytes(buf, meta, pageNum);
    //   LeafNode leaf1 = LeafNode.fromBytes(buf, meta, pageNum);
    //
    // This scenario looks like this:
    //
    //   HEAP                        | DISK
    //   ===============================================================
    //   leaf0                       | page 42
    //   +-------------------------+ | +-------+-------+-------+-------+
    //   | keys = [k0, k1, k2]     | | | k0:r0 | k1:r1 | k2:r2 |       |
    //   | rids = [r0, r1, r2]     | | +-------+-------+-------+-------+
    //   | pageNum = 42            | |
    //   +-------------------------+ |
    //                               |
    //   leaf1                       |
    //   +-------------------------+ |
    //   | keys = [k0, k1, k2]     | |
    //   | rids = [r0, r1, r2]     | |
    //   | pageNum = 42            | |
    //   +-------------------------+ |
    //                               |
    //
    // Now imagine we perform on operation on leaf0 like leaf0.put(k3, r3). The
    // in-memory values of leaf0 will be updated and they will be synced to disk.
    // But, the in-memory values of leaf1 will not be updated. That will look
    // like this:
    //
    //   HEAP                        | DISK
    //   ===============================================================
    //   leaf0                       | page 42
    //   +-------------------------+ | +-------+-------+-------+-------+
    //   | keys = [k0, k1, k2, k3] | | | k0:r0 | k1:r1 | k2:r2 | k3:r3 |
    //   | rids = [r0, r1, r2, r3] | | +-------+-------+-------+-------+
    //   | pageNum = 42            | |
    //   +-------------------------+ |
    //                               |
    //   leaf1                       |
    //   +-------------------------+ |
    //   | keys = [k0, k1, k2]     | |
    //   | rids = [r0, r1, r2]     | |
    //   | pageNum = 42            | |
    //   +-------------------------+ |
    //                               |
    //
    // Make sure your code (or your tests) doesn't use stale in-memory cached
    // values of keys and rids.
    private List<DataBox> keys;
    private List<RecordId> rids;

    // If this leaf is the rightmost leaf, then rightSibling is Optional.empty().
    // Otherwise, rightSibling is Optional.of(n) where n is the page number of
    // this leaf's right sibling.
    private Optional<Integer> rightSibling;

    // Constructors //////////////////////////////////////////////////////////////
    /**
     * Construct a brand new leaf node. The leaf will be persisted on a brand new
     * page allocated by metadata.getAllocator().
     */
    public LeafNode(BPlusTreeMetadata metadata, List<DataBox> keys,
                    List<RecordId> rids, Optional<Integer> rightSibling, BaseTransaction transaction) {
        this(metadata, metadata.getAllocator().allocPage(transaction), keys, rids,
             rightSibling, transaction);
    }

    /**
     * Construct a leaf node that is persisted to page `pageNum` allocated by
     * metadata.getAllocator().
     */
    private LeafNode(BPlusTreeMetadata metadata, int pageNum, List<DataBox> keys,
                     List<RecordId> rids, Optional<Integer> rightSibling, BaseTransaction transaction) {
        assert(keys.size() == rids.size());

        this.metadata = metadata;
        this.page = metadata.getAllocator().fetchPage(transaction, pageNum);
        this.keys = keys;
        this.rids = rids;
        this.rightSibling = rightSibling;
        sync(transaction);
    }

    // Core API //////////////////////////////////////////////////////////////////
    // See BPlusNode.get.
    @Override
    public LeafNode get(BaseTransaction transaction, DataBox key) {
        // Leaf nodes always return themselves since they are the final destination
        return this;
    }

    // See BPlusNode.getLeftmostLeaf.
    @Override
    public LeafNode getLeftmostLeaf(BaseTransaction transaction) {
        // A leaf node is its own leftmost leaf
        return this;
    }

    // See BPlusNode.put.
    @Override
    public Optional<Pair<DataBox, Integer>> put(BaseTransaction transaction, DataBox key, RecordId rid)
    throws BPlusTreeException {
        // Check for duplicate key
        if (keys.contains(key)) {
            throw new BPlusTreeException("Duplicate key: " + key);
        }

        // Find the correct position to insert the key (maintain sorted order)
        int insertIndex = 0;
        while (insertIndex < keys.size() && key.compareTo(keys.get(insertIndex)) > 0) {
            insertIndex++;
        }

        // Insert the key-rid pair at the correct position
        keys.add(insertIndex, key);
        rids.add(insertIndex, rid);

        // Check if we need to split (overflow when we have more than 2d entries)
        int maxEntries = 2 * metadata.getOrder();
        if (keys.size() <= maxEntries) {
            // No overflow - sync and return empty
            sync(transaction);
            return Optional.empty();
        }

        // Overflow! Need to split
        // Keep d entries in left node, move d+1 entries to right node
        int d = metadata.getOrder();

        // Create lists for the new right sibling
        var rightKeys = new ArrayList<>(keys.subList(d, keys.size()));
        var rightRids = new ArrayList<>(rids.subList(d, rids.size()));

        // Keep only d entries in this (left) node
        keys = new ArrayList<>(keys.subList(0, d));
        rids = new ArrayList<>(rids.subList(0, d));

        // Create new right sibling node
        LeafNode rightSibling = new LeafNode(metadata, rightKeys, rightRids, this.rightSibling, transaction);

        // Update this node's right sibling pointer to point to the new node
        this.rightSibling = Optional.of(rightSibling.getPage().getPageNum());

        // Sync both nodes
        sync(transaction);
        // rightSibling is already synced in its constructor

        // Return the split key (first key in right node) and right node's page number
        DataBox splitKey = rightKeys.get(0);
        int rightPageNum = rightSibling.getPage().getPageNum();

        return Optional.of(new Pair<>(splitKey, rightPageNum));
    }

    // See BPlusNode.bulkLoad.
    @Override
    public Optional<Pair<DataBox, Integer>> bulkLoad(BaseTransaction transaction,
            Iterator<Pair<DataBox, RecordId>> data,
            float fillFactor)
    throws BPlusTreeException {
        // Calculate the target number of entries based on fillFactor
        // Round up: with d=5 and fillFactor=0.75, we want 8/10 = ceil(10 * 0.75) entries
        int maxEntries = 2 * metadata.getOrder();
        int targetEntries = (int) Math.ceil(maxEntries * fillFactor);

        // Load data into this leaf node until we reach targetEntries or run out of data
        while (data.hasNext() && keys.size() < targetEntries) {
            Pair<DataBox, RecordId> pair = data.next();
            keys.add(pair.getFirst());
            rids.add(pair.getSecond());
        }

        // Sync this node
        sync(transaction);

        // If no more data, we're done
        if (!data.hasNext()) {
            return Optional.empty();
        }

        // There's more data - create a right sibling with just one record
        Pair<DataBox, RecordId> nextPair = data.next();
        var rightKeys = new ArrayList<DataBox>();
        var rightRids = new ArrayList<RecordId>();
        rightKeys.add(nextPair.getFirst());
        rightRids.add(nextPair.getSecond());

        // Create new right sibling node
        LeafNode rightSibling = new LeafNode(metadata, rightKeys, rightRids, this.rightSibling, transaction);

        // Update this node's right sibling pointer
        this.rightSibling = Optional.of(rightSibling.getPage().getPageNum());
        sync(transaction);

        // Return the split key (first key in right node) and right node's page number
        DataBox splitKey = rightKeys.get(0);
        int rightPageNum = rightSibling.getPage().getPageNum();

        return Optional.of(new Pair<>(splitKey, rightPageNum));
    }

    // See BPlusNode.remove.
    @Override
    public void remove(BaseTransaction transaction, DataBox key) {
        // Find the index of the key to remove
        int index = keys.indexOf(key);

        // If the key is not found, do nothing
        if (index == -1) {
            return;
        }

        // Remove the key and its corresponding record id
        keys.remove(index);
        rids.remove(index);

        // Sync the changes to disk
        sync(transaction);
    }

    // Iterators /////////////////////////////////////////////////////////////////
    /** Return the record id associated with `key`. */
    public Optional<RecordId> getKey(DataBox key) {
        int index = keys.indexOf(key);
        return index == -1 ? Optional.empty() : Optional.of(rids.get(index));
    }

    /**
     * Returns an iterator over all the keys present in this node
     */
    public Iterator<DataBox> scanKeys() {
        return keys.iterator();
    }

    /**
     * Returns an iterator over the record ids of this leaf in ascending order of
     * their corresponding keys.
     */
    public Iterator<RecordId> scanAll() {
        return rids.iterator();
    }

    // Helpers ///////////////////////////////////////////////////////////////////
    @Override
    public Page getPage() {
        return page;
    }

    /** Returns the right sibling of this leaf, if it has one. */
    public Optional<LeafNode> getRightSibling(BaseTransaction transaction) {
        return rightSibling.flatMap(pageNum -> Optional.of(LeafNode.fromBytes(transaction, metadata, pageNum)));
    }

    /**
     * Returns the largest number d such that the serialization of a LeafNode
     * with 2d entries will fit on a single page of size `pageSizeInBytes`.
     */
    public static int maxOrder(int pageSizeInBytes, Type keySchema) {
        // A leaf node with k entries takes up the following number of bytes:
        //
        //   1 + 4 + 4 + k * (keySize + ridSize)
        //
        // where
        //
        //   - 1 is the number of bytes used to store isLeaf,
        //   - 4 is the number of bytes used to store a sibling pointer,
        //   - 4 is the number of bytes used to store k,
        //   - keySize is the number of bytes used to store a DataBox of type
        //     keySchema, and
        //   - ridSize is the number of bytes of a RecordId.
        //
        // Solving the following equation
        //
        //   k * (keySize + ridSize) + 9 <= pageSizeInBytes
        //
        // we get
        //
        //   k = (pageSizeInBytes - 9) / (keySize + ridSize)
        //
        // The order d is half of k.
        int keySize = keySchema.getSizeInBytes();
        int ridSize = RecordId.getSizeInBytes();
        int k = (pageSizeInBytes - 9) / (keySize + ridSize);
        return k / 2;
    }

    // For testing only.
    List<DataBox> getKeys() {
        return keys;
    }

    // For testing only.
    List<RecordId> getRids() {
        return rids;
    }

    // Pretty Printing ///////////////////////////////////////////////////////////
    @Override
    public String toString() {
        return String.format("LeafNode(pageNum=%s, keys=%s, rids=%s)",
                             page.getPageNum(), keys, rids);
    }

    @Override
    public String toSexp(BaseTransaction transaction) {
        var ss = new ArrayList<String>();
        for (int i = 0; i < keys.size(); ++i) {
            String key = keys.get(i).toString();
            String rid = rids.get(i).toSexp();
            ss.add(String.format("(%s %s)", key, rid));
        }
        return String.format("(%s)", String.join(" ", ss));
    }

    /**
     * Given a leaf with page number 1 and three (key, rid) pairs (0, (0, 0)),
     * (1, (1, 1)), and (2, (2, 2)), the corresponding dot fragment is:
     * <p>
     *   node1[label = "{0: (0 0)|1: (1 1)|2: (2 2)}"];
     */
    @Override
    public String toDot(BaseTransaction transaction) {
        var ss = new ArrayList<String>();
        for (int i = 0; i < keys.size(); ++i) {
            ss.add(String.format("%s: %s", keys.get(i), rids.get(i).toSexp()));
        }
        int pageNum = getPage().getPageNum();
        String s = String.join("|", ss);
        return String.format("  node%d[label = \"{%s}\"];", pageNum, s);
    }

    // Serialization /////////////////////////////////////////////////////////////
    @Override
    public byte[] toBytes() {
        // When we serialize a leaf node, we write:
        //
        //   a. the literal value 1 (1 byte) which indicates that this node is a
        //      leaf node,
        //   b. the value 1 or 0 (1 byte) which indicates whether this node has a right sibling
        //   c. the page id (4 bytes) of our right sibling, this field is ignored if the
        //      right sibling indicator is 0.
        //   d. the number (4 bytes) of keys (K) this leaf node contains {key, rid} pairs this leaf node contains.
        //   e. the K {key, rid} pairs in array style. [ {k1, r1}, {k2, r2}, ..., ]
        //
        // For example, the following bytes:
        //                                              key 1            rid 1            key 2            rid 2
        //                                           ___________   _________________   ___________   _________________
        //                                          /           \ /                 \ /           \ /                 \
        //   +----+----+-------------+-------------+-------------+-------------------+-------------+-------------------+
        //   | 01 | 01 | 00 00 00 04 | 00 00 00 02 | 00 00 00 05 | 00 00 00 03 00 01 | 00 00 00 07 | 00 00 00 04 00 06 |
        //   +----+----+-------------+-------------+-------------+-------------------+-------------+-------------------+
        //    \__/ \__/ \___________/ \___________/ \_________________________________________________________________/
        //     a     b        c             d                                        e
        //
        // represent a leaf node having a sibling on page 4, two keys with its corresponding records [{5, (3, 1)}, {7, (4, 6)}]

        // Calculate sizes
        int isLeafSize = 1;
        int hasRightSiblingSize = 1;
        int rightSiblingPageSize = Integer.BYTES;
        int numKeysSize = Integer.BYTES;
        int keySize = metadata.getKeySchema().getSizeInBytes();
        int ridSize = RecordId.getSizeInBytes();
        int entriesSize = keys.size() * (keySize + ridSize);

        int totalSize = isLeafSize + hasRightSiblingSize + rightSiblingPageSize + numKeysSize + entriesSize;

        // Allocate buffer
        ByteBuffer buf = ByteBuffer.allocate(totalSize);

        // a. Write isLeaf = 1
        buf.put((byte) 1);

        // b. Write hasRightSibling (1 if present, 0 if not)
        buf.put((byte) (rightSibling.isPresent() ? 1 : 0));

        // c. Write right sibling page number (ignored if not present)
        buf.putInt(rightSibling.orElse(0));

        // d. Write number of keys
        buf.putInt(keys.size());

        // e. Write key-rid pairs
        for (int i = 0; i < keys.size(); i++) {
            buf.put(keys.get(i).toBytes());
            buf.put(rids.get(i).toBytes());
        }

        return buf.array();
    }

    /**
     * LeafNode.fromBytes(m, p) loads a LeafNode from page p of
     * meta.getAllocator().
     */
    public static LeafNode fromBytes(BaseTransaction transaction, BPlusTreeMetadata metadata,
                                     int pageNum) {
        // Fetch the page and get buffer
        Page page = metadata.getAllocator().fetchPage(transaction, pageNum);
        Buffer buf = page.getBuffer(transaction);

        // a. Read and verify isLeaf byte
        byte isLeaf = buf.get();
        assert(isLeaf == (byte) 1);

        // b. Read hasRightSibling indicator
        byte hasRightSibling = buf.get();

        // c. Read right sibling page number
        int rightSiblingPageNum = buf.getInt();

        // d. Read number of keys
        int numKeys = buf.getInt();

        // e. Read key-rid pairs
        var keys = new ArrayList<DataBox>();
        var rids = new ArrayList<RecordId>();

        for (int i = 0; i < numKeys; i++) {
            // Read key
            keys.add(DataBox.fromBytes(buf, metadata.getKeySchema()));
            // Read rid
            rids.add(RecordId.fromBytes(buf));
        }

        // Build Optional<Integer> for rightSibling
        Optional<Integer> rightSibling = (hasRightSibling == 1)
            ? Optional.of(rightSiblingPageNum)
            : Optional.empty();

        // Create and return the LeafNode
        return new LeafNode(metadata, pageNum, keys, rids, rightSibling, transaction);
    }

    // Builtins //////////////////////////////////////////////////////////////////
    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        }
        if (!(o instanceof LeafNode node)) {
            return false;
        }
        return page.getPageNum() == node.page.getPageNum() &&
               keys.equals(node.keys) &&
               rids.equals(node.rids) &&
               rightSibling.equals(node.rightSibling);
    }

    @Override
    public int hashCode() {
        return Objects.hash(page.getPageNum(), keys, rids, rightSibling);
    }
}
