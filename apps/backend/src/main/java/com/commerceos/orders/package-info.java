@org.springframework.modulith.ApplicationModule(
        id = "orders",
        displayName = "Orders",
        allowedDependencies = {
            "catalog :: application",
            "inventory :: application",
            "customers :: application",
            "tenancy :: application",
            "shared :: *"
        })
package com.commerceos.orders;
