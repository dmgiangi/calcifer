ALTER TABLE shopping_carts ADD UNIQUE (space_id, id);

CREATE TABLE shopping_cart_positions (
    space_id uuid NOT NULL,
    account_id uuid NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    cart_id uuid NOT NULL,
    position bigint NOT NULL CHECK (position > 0),
    PRIMARY KEY (space_id, account_id, cart_id),
    UNIQUE (space_id, account_id, position),
    FOREIGN KEY (space_id, cart_id) REFERENCES shopping_carts(space_id, id) ON DELETE CASCADE
);

CREATE INDEX shopping_cart_positions_by_cart ON shopping_cart_positions (space_id, cart_id);
