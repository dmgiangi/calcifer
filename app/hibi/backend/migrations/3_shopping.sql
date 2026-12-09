CREATE TABLE shopping_carts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    space_id uuid NOT NULL REFERENCES spaces(id) ON DELETE CASCADE,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX shopping_carts_by_space ON shopping_carts (space_id, created_at, id);

CREATE TABLE shopping_items (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    cart_id uuid NOT NULL REFERENCES shopping_carts(id) ON DELETE CASCADE,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    quantity text CHECK (char_length(quantity) BETWEEN 1 AND 60),
    note text CHECK (char_length(note) BETWEEN 1 AND 280),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX shopping_items_by_cart ON shopping_items (cart_id, created_at, id);
