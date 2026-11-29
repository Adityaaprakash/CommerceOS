@org.springframework.modulith.ApplicationModule(
        id = "orders",
        displayName = "Orders",
        allowedDependencies = {"catalog", "inventory", "customers", "tenancy", "shared :: *"})
package com.commerceos.orders;
