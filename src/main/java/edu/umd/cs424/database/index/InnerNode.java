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
 * A inner node of a B+ tree. Every inner node in a B+ tree of order d stores
 * between d and 2d keys. An inner node with k keys stores k + 1 "pointers" to
 * children nodes (where a pointer is just a page number). Moreover, every
 * inner node is serialized and persisted on a single page; see toBytes and
 * fromBytes for details on how an inner node is serialized. For example, here
 * is an illustration of an order 2 inner node:
 * <p>
 *     +----+----+----+----+
 *     | 10 | 20 | 30 |    |
 *     +----+----+----+----+
 *    /     |    |     \
 */
class InnerNode extends BPlusNode {
    // Metadata about the B+ tree that this node belongs to.
    private final BPlusTreeMetadata metadata;

    // The page on which this leaf is serialized.
    private final Page page;

    // The keys and child pointers of this inner node. See the comment above
    // LeafNode.keys and LeafNode.rids in LeafNode.java for a warning on the
    // difference between the keys and children here versus the keys and children
    // stored on disk.
    private List<DataBox> keys;
    private List<Integer> children;

    // Constructors //////////////////////////////////////////////////////////////
    /**
     * Construct a brand new inner node. The inner node will be persisted on a
     * brand new page allocated by metadata.getAllocator().
     */
    public InnerNode(BPlusTreeMetadata metadata, List<DataBox> keys,
                     List<Integer> children, BaseTransaction transaction) {
        this(metadata, metadata.getAllocator().allocPage(transaction), keys, children, transaction);
    }

    /**
     * Construct an inner node that is persisted to page `pageNum` allocated by
     * metadata.getAllocator().
     */
    private InnerNode(BPlusTreeMetadata metadata, int pageNum, List<DataBox> keys,
                      List<Integer> children, BaseTransaction transaction) {
        assert(keys.size() <= 2 * metadata.getOrder());
        assert(keys.size() + 1 == children.size());

        this.metadata = metadata;
        this.page = metadata.getAllocator().fetchPage(transaction, pageNum);
        this.keys = keys;
        this.children = children;
        sync(transaction);
    }

    // Core API //////////////////////////////////////////////////////////////////
    // See BPlusNode.get.
    @Override
    public LeafNode get(BaseTransaction transaction, DataBox key) {
        // Use numLessThanEqual helper to find which child to navigate to
        // If there are k keys <= key, we go to child k
        int childIndex = numLessThanEqual(key, keys);
        BPlusNode child = getChild(transaction, childIndex);
        return child.get(transaction, key);
    }

    // See BPlusNode.getLeftmostLeaf.
    @Override
    public LeafNode getLeftmostLeaf(BaseTransaction transaction) {
        // Always go to the first (leftmost) child
        BPlusNode leftmostChild = getChild(transaction, 0);
        return leftmostChild.getLeftmostLeaf(transaction);
    }

    // See BPlusNode.put.
    @Override
    public Optional<Pair<DataBox, Integer>> put(BaseTransaction transaction, DataBox key, RecordId rid)
    throws BPlusTreeException {
        // Find which child should receive this key
        int childIndex = numLessThanEqual(key, keys);
        BPlusNode child = getChild(transaction, childIndex);

        // Recursively insert into the child
        Optional<Pair<DataBox, Integer>> splitResult = child.put(transaction, key, rid);

        // If child didn't split, we're done
        if (splitResult.isEmpty()) {
            return Optional.empty();
        }

        // Child split! We need to insert the split key and new child pointer
        DataBox splitKey = splitResult.get().getFirst();
        int newChildPageNum = splitResult.get().getSecond();

        // Insert the new key and child pointer at the correct position
        // The new child goes to the right of the split key
        keys.add(childIndex, splitKey);
        children.add(childIndex + 1, newChildPageNum);

        // Check if this inner node overflows (more than 2d keys)
        int maxKeys = 2 * metadata.getOrder();
        if (keys.size() <= maxKeys) {
            // No overflow - sync and return empty
            sync(transaction);
            return Optional.empty();
        }

        // Overflow! Need to split this inner node
        // Keep d keys in left, move d keys to right, push middle key up
        int d = metadata.getOrder();

        // Split: left gets keys[0..d-1], middle is keys[d], right gets keys[d+1..2d]
        DataBox middleKey = keys.get(d);

        // Create lists for the new right sibling
        var rightKeys = new ArrayList<>(keys.subList(d + 1, keys.size()));
        var rightChildren = new ArrayList<>(children.subList(d + 1, children.size()));

        // Keep only d keys in this (left) node
        keys = new ArrayList<>(keys.subList(0, d));
        children = new ArrayList<>(children.subList(0, d + 1));

        // Create new right sibling inner node
        InnerNode rightSibling = new InnerNode(metadata, rightKeys, rightChildren, transaction);

        // Sync this node
        sync(transaction);
        // rightSibling is already synced in its constructor

        // Return the middle key and right sibling's page number
        return Optional.of(new Pair<>(middleKey, rightSibling.getPage().getPageNum()));
    }

    // See BPlusNode.bulkLoad.
    @Override
    public Optional<Pair<DataBox, Integer>> bulkLoad(BaseTransaction transaction, Iterator<Pair<DataBox, RecordId>> data, float fillFactor)
    throws BPlusTreeException {
        // Repeatedly try to bulk load the rightmost child until either:
        // 1. The inner node is full (has 2d keys), OR
        // 2. There is no more data

        while (data.hasNext()) {
            // Get the rightmost child
            int rightmostChildIndex = children.size() - 1;
            BPlusNode rightmostChild = getChild(transaction, rightmostChildIndex);

            // Try to bulk load into the rightmost child
            Optional<Pair<DataBox, Integer>> splitResult = rightmostChild.bulkLoad(transaction, data, fillFactor);

            // If the child didn't split, we're done
            if (splitResult.isEmpty()) {
                return Optional.empty();
            }

            // Child split! Insert the split key and new child pointer
            DataBox splitKey = splitResult.get().getFirst();
            int newChildPageNum = splitResult.get().getSecond();

            // Add the split key and new child to this inner node
            keys.add(splitKey);
            children.add(newChildPageNum);

            // Check if this inner node is now full (has 2d keys)
            int maxKeys = 2 * metadata.getOrder();
            if (keys.size() >= maxKeys) {
                // Inner node is full - need to split
                int d = metadata.getOrder();

                // Split: left gets keys[0..d-1], middle is keys[d], right gets keys[d+1..2d-1]
                DataBox middleKey = keys.get(d);

                // Create lists for the new right sibling
                var rightKeys = new ArrayList<>(keys.subList(d + 1, keys.size()));
                var rightChildren = new ArrayList<>(children.subList(d + 1, children.size()));

                // Keep only d keys in this (left) node
                keys = new ArrayList<>(keys.subList(0, d));
                children = new ArrayList<>(children.subList(0, d + 1));

                // Create new right sibling inner node
                InnerNode rightSibling = new InnerNode(metadata, rightKeys, rightChildren, transaction);

                // Sync this node
                sync(transaction);

                // Return the middle key and right sibling's page number
                return Optional.of(new Pair<>(middleKey, rightSibling.getPage().getPageNum()));
            }

            // Inner node is not full yet, sync and continue
            sync(transaction);
        }

        // No more data
        return Optional.empty();
    }

    // See BPlusNode.remove.
    @Override
    public void remove(BaseTransaction transaction, DataBox key) {
        // Find which child should contain this key
        int childIndex = numLessThanEqual(key, keys);
        BPlusNode child = getChild(transaction, childIndex);

        // Recursively remove from the child
        child.remove(transaction, key);
    }

    // Helpers ///////////////////////////////////////////////////////////////////
    @Override
    public Page getPage() {
        return page;
    }

    private BPlusNode getChild(BaseTransaction transaction, int i) {
        int pageNum = children.get(i);
        return BPlusNode.fromBytes(transaction, metadata, pageNum);
    }

    // Just for testing.
    List<DataBox> getKeys() {
        return keys;
    }

    // Just for testing.
    List<Integer> getChildren() {
        return children;
    }

    /**
     * Returns the largest number d such that the serialization of an InnerNode
     * with 2d keys will fit on a single page of size `pageSizeInBytes`.
     */
    public static int maxOrder(int pageSizeInBytes, Type keySchema) {
        // A leaf node with k entries takes up the following number of bytes:
        //
        //   1 + 4 + (k * keySize) + ((k + 1) * 4)
        //
        // where
        //
        //   - 1 is the number of bytes used to store isLeaf,
        //   - 4 is the number of bytes used to store k,
        //   - keySize is the number of bytes used to store a DataBox of type
        //     keySchema, and
        //   - 4 is the number of bytes used to store a child pointer.
        //
        // Solving the following equation
        //
        //   5 + (k * keySize) + ((k + 1) * 4) <= pageSizeInBytes
        //
        // we get
        //
        //   k = (pageSizeInBytes - 9) / (keySize + 4)
        //
        // The order d is half of k.
        int keySize = keySchema.getSizeInBytes();
        int k = (pageSizeInBytes - 9) / (keySize + 4);
        return k / 2;
    }

    // Pretty Printing ///////////////////////////////////////////////////////////
    @Override
    public String toString() {
        String s = "(";
        for (int i = 0; i < keys.size(); ++i) {
            s += children.get(i) + " " + keys.get(i) + " ";
        }
        s += children.get(children.size() - 1) + ")";
        return s;
    }

    @Override
    public String toSexp(BaseTransaction transaction) {
        String s = "(";
        for (int i = 0; i < keys.size(); ++i) {
            s += getChild(transaction, i).toSexp(transaction);
            s += " " + keys.get(i) + " ";
        }
        s += getChild(transaction, children.size() - 1).toSexp(transaction) + ")";
        return s;
    }

    /**
     * An inner node on page 0 with a single key k and two children on page 1 and
     * 2 is turned into the following DOT fragment:
     *
     *   node0[label = "<f0>|k|<f1>"];
     *   ... // children
     *   "node0":f0 -> "node1";
     *   "node0":f1 -> "node2";
     */
    @Override
    public String toDot(BaseTransaction transaction) {
        var ss = new ArrayList<String>();
        for (int i = 0; i < keys.size(); ++i) {
            ss.add(String.format("<f%d>", i));
            ss.add(keys.get(i).toString());
        }
        ss.add(String.format("<f%d>", keys.size()));

        int pageNum = getPage().getPageNum();
        String s = String.join("|", ss);
        String node = String.format("  node%d[label = \"%s\"];", pageNum, s);

        var lines = new ArrayList<String>();
        lines.add(node);
        for (int i = 0; i < children.size(); ++i) {
            BPlusNode child = getChild(transaction, i);
            int childPageNum = child.getPage().getPageNum();
            lines.add(child.toDot(transaction));
            lines.add(String.format("  \"node%d\":f%d -> \"node%d\";",
                                    pageNum, i, childPageNum));
        }

        return String.join("\n", lines);
    }

    // Serialization /////////////////////////////////////////////////////////////
    @Override
    public byte[] toBytes() {
        // When we serialize an inner node, we write:
        //
        //   a. the literal value 0 (1 byte) which indicates that this node is not
        //      a leaf node,
        //   b. the number (4 bytes) of keys (K) this inner node contains (which is
        //      one less than the number of children pointers),
        //   c. the first child pointer (4 bytes),
        //   d. the K following key, child entries in sequence. [ k1, c2, k2, c3, ..., ].
        //
        //      thus, c and d together will represent [ c1, k1, c2, k2, ..., kK, c{K+1} ].
        //
        // For example, the following bytes:
        //
        //                          child 1        key 1        child 2        key 2      child {k+1}
        //                        ___________   ___________   ___________   ___________   ___________
        //                       /           \ /           \ /           \ /           \ /           \
        //   +----+-------------+-------------+-------------+-------------+-------------+-------------+
        //   | 00 | 00 00 00 02 | 00 00 00 03 | 00 00 00 05 | 00 00 00 01 | 00 00 00 08 | 00 00 00 07 |
        //   +----+-------------+-------------+-------------+-------------+-------------+-------------+
        //    \__/ \___________/ \___________/ \_____________________________________________________/
        //     a         b             c                                  d
        //
        // would represent an inner node with 2 keys (i.e. 5 and 8) with three
        // children pointers (i.e. page 3, page 1, and page 7). This inner node
        // would be represented diagrammatically as:
        //
        //      +---+---+----+
        //      | 5 | 8 |    |
        //      +---+---+----+
        //     /    |    \
        //    3     1     7
        //
        // where 3, 1, 7 are page numbers.

        // All sizes are in bytes.
        int isLeafSize = 1;
        int numKeysSize = Integer.BYTES;
        int keysSize = metadata.getKeySchema().getSizeInBytes() * keys.size();
        int childrenSize = Integer.BYTES * children.size();
        int size = isLeafSize + numKeysSize + keysSize + childrenSize;

        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put((byte) 0);
        buf.putInt(keys.size());

        buf.putInt(children.get(0));
        for (int i = 0; i < keys.size(); ++i) {
            buf.put(keys.get(i).toBytes());
            buf.putInt(children.get(i + 1));
        }
        return buf.array();
    }

    /**
     * InnerNode.fromBytes(t, meta, p) loads a InnerNode from page p of
     * meta.getAllocator().
     */
    public static InnerNode fromBytes(BaseTransaction transaction, BPlusTreeMetadata metadata,
                                      int pageNum) {
        Page page = metadata.getAllocator().fetchPage(transaction, pageNum);
        Buffer buf = page.getBuffer(transaction);

        assert(buf.get() == (byte) 0);

        var keys = new ArrayList<DataBox>();
        var children = new ArrayList<Integer>();

        int k = buf.getInt();

        children.add(buf.getInt());
        for (int i = 0; i < k; ++i) {
            keys.add(DataBox.fromBytes(buf, metadata.getKeySchema()));
            children.add(buf.getInt());
        }

        assert(children.size() == k + 1);

        return new InnerNode(metadata, pageNum, keys, children, transaction);
    }

    // Builtins //////////////////////////////////////////////////////////////////
    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        }
        if (!(o instanceof InnerNode)) {
            return false;
        }
        InnerNode n = (InnerNode) o;
        return page.getPageNum() == n.page.getPageNum() &&
               keys.equals(n.keys) &&
               children.equals(n.children);
    }

    @Override
    public int hashCode() {
        return Objects.hash(page.getPageNum(), keys, children);
    }
}
